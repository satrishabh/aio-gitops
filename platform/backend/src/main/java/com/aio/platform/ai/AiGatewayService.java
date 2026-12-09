package com.aio.platform.ai;

import com.aio.platform.domain.AiUsage;
import com.aio.platform.repo.AiUsageRepo;
import com.anthropic.client.AnthropicClient;
import com.anthropic.client.okhttp.AnthropicOkHttpClient;
import com.anthropic.core.JsonValue;
import com.anthropic.errors.AnthropicServiceException;
import com.anthropic.errors.RateLimitException;
import com.anthropic.models.messages.Base64ImageSource;
import com.anthropic.models.messages.ContentBlock;
import com.anthropic.models.messages.ContentBlockParam;
import com.anthropic.models.messages.ImageBlockParam;
import com.anthropic.models.messages.Message;
import com.anthropic.models.messages.MessageCreateParams;
import com.anthropic.models.messages.MessageParam;
import com.anthropic.models.messages.OutputConfig;
import com.anthropic.models.messages.StopReason;
import com.anthropic.models.messages.TextBlockParam;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Platform-provided Claude for approved apps (the Sarvaikam assistant): the platform's Anthropic key never
 * leaves the server. Each user has a daily token allowance; only counts are stored, never prompts or replies.
 * The model is chosen here from the request's context ({@link ModelStrategy}), never by the client.
 */
@Service
public class AiGatewayService {
    public static final int MAX_CHARS = 400_000, MAX_MESSAGES = 200, MAX_IMAGES = 8, MAX_OUTPUT = 8_192, PER_MINUTE = 20;
    static final Set<String> IMAGE_TYPES = Set.of("image/jpeg", "image/png", "image/gif", "image/webp");

    /** A client error: shown to the user as is. {@code status} is the HTTP status to answer with. */
    public static class AiException extends RuntimeException {
        public final int status;
        public AiException(int status, String message) { super(message); this.status = status; }
    }

    public record Request(String task, String system, List<Map<String, Object>> messages, Integer maxTokens) {}
    public record Allowance(long used, long limit, long remaining, Instant resetsAt) {}
    /** Published after each answered request, so others (product mail) can react to the allowance. */
    public record AllowanceUsed(String subject, Allowance before, Allowance after) {}
    public record Reply(String text, String model, String tier, String why, String stopReason, long inputTokens, long outputTokens, Allowance allowance) {}

    private final boolean enabled;
    private final String apiKey;
    private final long dailyTokens;
    private final AiUsageRepo usage;
    private final Clock clock;
    private final Map<String, Deque<Long>> recent = new ConcurrentHashMap<>();
    private volatile Function<MessageCreateParams, Message> caller;
    private org.springframework.context.ApplicationEventPublisher events;

    @Autowired(required = false)
    void setEvents(org.springframework.context.ApplicationEventPublisher events) { this.events = events; }

    @Autowired
    public AiGatewayService(@Value("${app.ai-gateway.enabled:false}") boolean enabled,
                            @Value("${app.assistant.api-key:}") String apiKey,
                            @Value("${app.ai-gateway.daily-tokens:200000}") long dailyTokens,
                            AiUsageRepo usage) {
        this(enabled, apiKey, dailyTokens, usage, Clock.systemUTC(), null);
    }

    AiGatewayService(boolean enabled, String apiKey, long dailyTokens, AiUsageRepo usage, Clock clock,
                     Function<MessageCreateParams, Message> caller) {
        this.enabled = enabled;
        this.apiKey = apiKey;
        this.dailyTokens = dailyTokens;
        this.usage = usage;
        this.clock = clock;
        this.caller = caller;
    }

    public boolean enabled() { return enabled && apiKey != null && !apiKey.isBlank(); }

    private Function<MessageCreateParams, Message> caller() {
        if (caller == null) {
            synchronized (this) {
                if (caller == null) {
                    AnthropicClient client = AnthropicOkHttpClient.builder().apiKey(apiKey).build();
                    caller = p -> client.messages().create(p);
                }
            }
        }
        return caller;
    }

    private LocalDate today() { return LocalDate.now(clock.withZone(ZoneOffset.UTC)); }

    public Allowance allowance(String subject) {
        long used = usage.findBySubjectAndDay(subject, today()).map(AiUsage::total).orElse(0L);
        return new Allowance(used, dailyTokens, Math.max(0, dailyTokens - used), today().plusDays(1).atStartOfDay().toInstant(ZoneOffset.UTC));
    }

    public Reply complete(String subject, Request req) {
        if (!enabled()) throw new AiException(404, "Platform-provided Claude isn't turned on for this AIO installation.");
        if (subject == null) throw new AiException(401, "Sign in first.");
        List<MessageParam> messages = validate(req);
        Allowance before = allowance(subject);
        if (before.remaining() <= 0) throw new AiException(429, "You've used today's Claude allowance (" + before.limit() + " tokens). It resets at midnight UTC.");
        throttle(subject);

        ModelStrategy.Choice choice = ModelStrategy.pick(context(req));
        ModelStrategy.Tier tier = choice.tier();
        long maxOut = Math.max(256, Math.min(Math.min(req.maxTokens() == null ? 4096 : req.maxTokens(), MAX_OUTPUT), before.remaining()));
        MessageCreateParams.Builder b = MessageCreateParams.builder()
                .model(tier.model)
                .maxTokens(maxOut)
                .outputConfig(OutputConfig.builder().effort(OutputConfig.Effort.of(tier.effort)).build())
                .messages(messages);
        if (req.system() != null && !req.system().isBlank()) b.systemOfTextBlockParams(List.of(TextBlockParam.builder().text(req.system()).build()));
        if (tier.serverFallback()) {
            b.putAdditionalHeader("anthropic-beta", "server-side-fallback-2026-07-01")
             .putAdditionalBodyProperty("fallbacks", JsonValue.from("default"));
        }

        Message res;
        try {
            res = caller().apply(b.build());
        } catch (RateLimitException e) {
            throw new AiException(503, "Claude is busy right now. Try again in a minute.");
        } catch (AnthropicServiceException e) {
            throw new AiException(502, "Claude couldn't answer (" + e.statusCode() + ").");
        }
        StringBuilder text = new StringBuilder();
        for (ContentBlock block : res.content()) block.text().ifPresent(t -> text.append(t.text()));
        StopReason stop = res.stopReason().orElse(StopReason.END_TURN);
        if (StopReason.REFUSAL.equals(stop) && text.isEmpty()) text.append("Claude declined to answer this request.");
        long in = res.usage().inputTokens(), out = res.usage().outputTokens();
        record(subject, in, out);
        Allowance after = allowance(subject);
        if (events != null) events.publishEvent(new AllowanceUsed(subject, before, after));
        return new Reply(text.toString(), res.model().asString(), tier.name().toLowerCase(), choice.why(), stop.toString(), in, out, after);
    }

    @Transactional
    void record(String subject, long in, long out) {
        AiUsage u = usage.findBySubjectAndDay(subject, today()).orElseGet(() -> {
            AiUsage n = new AiUsage(); n.subject = subject; n.day = today(); return n;
        });
        u.inputTokens += in; u.outputTokens += out; u.requests++;
        usage.save(u);
    }

    /** At most PER_MINUTE requests per user in any 60 seconds (in memory, per instance). */
    private void throttle(String subject) {
        long now = clock.millis();
        Deque<Long> q = recent.computeIfAbsent(subject, k -> new ArrayDeque<>());
        synchronized (q) {
            while (!q.isEmpty() && now - q.peekFirst() > 60_000) q.pollFirst();
            if (q.size() >= PER_MINUTE) throw new AiException(429, "Too many requests. Wait a minute and try again.");
            q.addLast(now);
        }
    }

    static ModelStrategy.Context context(Request req) {
        List<Map<String, Object>> msgs = req.messages();
        int at = msgs.size() - 1;
        while (at >= 0 && !("user".equals(msgs.get(at).get("role")) && !isToolResponse(msgs.get(at)))) at--;
        String last = at >= 0 ? text(msgs.get(at).get("content")) : "";
        long total = (req.system() == null ? 0 : req.system().length());
        boolean images = false;
        for (Map<String, Object> m : msgs) { total += text(m.get("content")).length(); images |= hasImage(m.get("content")); }
        int rounds = 0;
        for (int i = at + 1; i < msgs.size(); i++) if (isToolResponse(msgs.get(i))) rounds++;
        return new ModelStrategy.Context(req.task() == null ? "chat" : req.task(), last.strip(), total, images, rounds);
    }

    private static boolean isToolResponse(Map<String, Object> m) {
        return "user".equals(m.get("role")) && text(m.get("content")).stripLeading().startsWith("<tool_response>");
    }

    static String text(Object content) {
        if (content instanceof String s) return s;
        StringBuilder sb = new StringBuilder();
        if (content instanceof List<?> parts) for (Object p : parts)
            if (p instanceof Map<?, ?> part && "text".equals(part.get("type")) && part.get("text") instanceof String t) sb.append(t).append(' ');
        return sb.toString();
    }

    private static boolean hasImage(Object content) {
        if (!(content instanceof List<?> parts)) return false;
        for (Object p : parts) if (p instanceof Map<?, ?> part && "image".equals(part.get("type"))) return true;
        return false;
    }

    /** Text and base64 images only, user/assistant roles, size limits. */
    static List<MessageParam> validate(Request req) {
        if (req == null || req.messages() == null || req.messages().isEmpty()) throw new AiException(400, "No messages.");
        if (req.messages().size() > MAX_MESSAGES) throw new AiException(400, "Too many messages.");
        long chars = req.system() == null ? 0 : req.system().length();
        int images = 0;
        List<MessageParam> out = new ArrayList<>();
        for (Map<String, Object> m : req.messages()) {
            Object role = m.get("role");
            boolean user = "user".equals(role);
            if (!user && !"assistant".equals(role)) throw new AiException(400, "Messages must be from the user or the assistant.");
            List<ContentBlockParam> blocks = new ArrayList<>();
            Object content = m.get("content");
            if (content instanceof String s) { chars += s.length(); blocks.add(ContentBlockParam.ofText(TextBlockParam.builder().text(s).build())); }
            else if (content instanceof List<?> parts) {
                for (Object p : parts) {
                    if (!(p instanceof Map<?, ?> part)) throw new AiException(400, "Bad message part.");
                    if ("text".equals(part.get("type")) && part.get("text") instanceof String t) {
                        chars += t.length(); blocks.add(ContentBlockParam.ofText(TextBlockParam.builder().text(t).build()));
                    } else if ("image".equals(part.get("type")) && user && part.get("source") instanceof Map<?, ?> src
                            && "base64".equals(src.get("type")) && IMAGE_TYPES.contains(String.valueOf(src.get("media_type"))) && src.get("data") instanceof String data) {
                        if (++images > MAX_IMAGES) throw new AiException(400, "Too many images (at most " + MAX_IMAGES + ").");
                        chars += data.length() / 4;
                        blocks.add(ContentBlockParam.ofImage(ImageBlockParam.builder().source(Base64ImageSource.builder()
                                .data(data).mediaType(Base64ImageSource.MediaType.of(String.valueOf(src.get("media_type")))).build()).build()));
                    } else throw new AiException(400, "Only text and base64 images are supported.");
                }
            } else throw new AiException(400, "Bad message content.");
            if (blocks.isEmpty()) throw new AiException(400, "Empty message.");
            out.add(user ? MessageParam.ofUserOfContentBlockParams(blocks) : MessageParam.ofAssistantOfContentBlockParams(blocks));
        }
        if (chars > MAX_CHARS) throw new AiException(413, "The request is too long.");
        return out;
    }
}
