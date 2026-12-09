package com.aio.platform.ai;

import com.aio.platform.domain.AiUsage;
import com.aio.platform.repo.AiUsageRepo;
import com.anthropic.models.messages.ContentBlock;
import com.anthropic.models.messages.Message;
import com.anthropic.models.messages.MessageCreateParams;
import com.anthropic.models.messages.Model;
import com.anthropic.models.messages.StopReason;
import com.anthropic.models.messages.TextBlock;
import com.anthropic.models.messages.Usage;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AiGatewayServiceTest {
    final Map<String, AiUsage> rows = new HashMap<>();
    final List<MessageCreateParams> sent = new ArrayList<>();
    AiUsageRepo repo;
    AiGatewayService ai;
    Instant now = Instant.parse("2026-12-08T10:00:00Z");
    final Clock clock = new Clock() {
        public java.time.ZoneId getZone() { return ZoneOffset.UTC; }
        public Clock withZone(java.time.ZoneId z) { return this; }
        public Instant instant() { return now; }
    };
    /** In-memory ledger: (subject, at, tokens). */
    record Row(String subject, Instant at, long tokens) {}
    final List<Row> ledgerRows = new ArrayList<>();
    final UsageLedger ledger = new UsageLedger() {
        public void add(String s, Instant at, long t) { ledgerRows.add(new Row(s, at, t)); }
        public long sumSince(String s, Instant since) { return ledgerRows.stream().filter(x -> x.subject().equals(s) && x.at().isAfter(since)).mapToLong(Row::tokens).sum(); }
        public Instant firstSince(String s, Instant since) { return ledgerRows.stream().filter(x -> x.subject().equals(s) && x.at().isAfter(since)).map(Row::at).min(Instant::compareTo).orElse(null); }
        public int pruneBefore(Instant b) { int n = ledgerRows.size(); ledgerRows.removeIf(x -> x.at().isBefore(b)); return n - ledgerRows.size(); }
    };
    long outTokens = 50;

    static Message reply(String text, String model, long in, long out, StopReason stop) {
        TextBlock t = mock(TextBlock.class); when(t.text()).thenReturn(text);
        ContentBlock b = mock(ContentBlock.class); when(b.text()).thenReturn(Optional.of(t));
        Usage u = mock(Usage.class); when(u.inputTokens()).thenReturn(in); when(u.outputTokens()).thenReturn(out);
        Message m = mock(Message.class);
        when(m.content()).thenReturn(List.of(b)); when(m.usage()).thenReturn(u);
        when(m.model()).thenReturn(Model.of(model)); when(m.stopReason()).thenReturn(Optional.of(stop));
        return m;
    }

    @BeforeEach void setUp() {
        repo = mock(AiUsageRepo.class);
        when(repo.findBySubjectAndDay(anyString(), any(LocalDate.class))).thenAnswer(i -> Optional.ofNullable(rows.get(i.getArgument(0) + "@" + i.getArgument(1))));
        when(repo.save(any(AiUsage.class))).thenAnswer(i -> { AiUsage u = i.getArgument(0); rows.put(u.subject + "@" + u.day, u); return u; });
        ai = service(1_000);
    }

    AiGatewayService service(long window) { return service(window, window * 10); }

    AiGatewayService service(long window, long weekly) {
        return new AiGatewayService(true, "sk-ant-test", new AiGatewayService.Limits(window, 5, weekly), repo, ledger, clock, p -> { sent.add(p); return reply("Hello!", p.model().asString(), 100, outTokens, StopReason.END_TURN); });
    }

    static AiGatewayService.Request ask(String text) {
        return new AiGatewayService.Request("chat", "You are Sarvaikam", List.of(Map.of("role", "user", "content", text)), null);
    }

    @Test void smallTalkGoesToHaikuWithoutFallback() {
        var r = ai.complete("alice", ask("hi"));
        assertThat(r.text()).isEqualTo("Hello!");
        assertThat(r.model()).isEqualTo("claude-haiku-5-5");
        assertThat(r.tier()).isEqualTo("quick");
        assertThat(sent.get(0)._additionalBodyProperties()).doesNotContainKey("fallbacks");
        assertThat(sent.get(0).system()).isPresent();
    }

    @Test void hardQuestionsGoToOpusWithServerFallbackAndTheClientCannotChooseTheModel() {
        var r = ai.complete("alice", ask("Why does my deploy fail with a race condition?"));
        assertThat(r.model()).isEqualTo("claude-opus-5-5");
        assertThat(r.why()).isEqualTo("hard question");
        assertThat(sent.get(0)._additionalBodyProperties()).containsKey("fallbacks");
        assertThat(ai.complete("alice", ask("Suggest a name for my bakery")).model()).isEqualTo("claude-sonnet-5-5");
    }

    @Test void countsTokensPerUserInA5HourWindowAndStopsAtTheCap() {
        var r = ai.complete("alice", ask("hi"));
        assertThat(r.allowance().used()).isEqualTo(150);
        assertThat(r.allowance().remaining()).isEqualTo(850);
        assertThat(r.allowance().period()).isEqualTo("5h");
        assertThat(r.allowance().resetsAt()).isEqualTo(Instant.parse("2026-12-08T15:00:00Z"));
        outTokens = 900;
        ai.complete("alice", ask("hi"));                                   // goes over: counted in full
        assertThatThrownBy(() -> ai.complete("alice", ask("hi")))
                .isInstanceOfSatisfying(AiGatewayService.AiException.class, e -> {
                    assertThat(e.status).isEqualTo(429);
                    assertThat(e.resetsAt).isEqualTo(Instant.parse("2026-12-08T15:00:00Z"));
                    assertThat(e.getMessage()).contains("this 5-hour").contains("15:00 UTC");
                });
        assertThat(ai.allowance("bob").remaining()).isEqualTo(1_000);    // other users unaffected
        assertThat(rows.get("alice@2026-12-08").requests).isEqualTo(2);
    }

    @Test void theWindowRollsTheFirstRequestLeavesAfter5Hours() {
        ai.complete("alice", ask("hi"));                                   // 10:00, 150
        now = now.plus(java.time.Duration.ofHours(3));
        ai.complete("alice", ask("hi"));                                   // 13:00, 150
        assertThat(ai.allowance("alice").used()).isEqualTo(300);
        now = Instant.parse("2026-12-08T15:00:01Z");                       // the 10:00 request has left
        var a = ai.allowance("alice");
        assertThat(a.used()).isEqualTo(150);
        assertThat(a.resetsAt()).isEqualTo(Instant.parse("2026-12-08T18:00:00Z"));
    }

    @Test void theWeeklyCapAppliesWhenTheWindowStillHasRoom() {
        ai = service(1_000, 400);
        ai.complete("alice", ask("hi"));
        now = now.plus(java.time.Duration.ofHours(6));
        ai.complete("alice", ask("hi"));
        now = now.plus(java.time.Duration.ofHours(6));
        ai.complete("alice", ask("hi"));                                   // 450 this week, 150 in this window
        var a = ai.allowance("alice");
        assertThat(a.period()).isEqualTo("week");
        assertThat(a.remaining()).isZero();
        assertThat(a.resetsAt()).isEqualTo(Instant.parse("2026-12-15T10:00:00Z"));
        assertThatThrownBy(() -> ai.complete("alice", ask("hi"))).hasMessageContaining("this week's");
    }

    @Test void onlyEightDaysOfCountsAreKept() {
        ai.complete("alice", ask("hi"));
        now = now.plus(java.time.Duration.ofDays(9));
        ai.complete("alice", ask("hi"));
        ai.prune();
        assertThat(ledgerRows).hasSize(1);
    }

    @Test void outputIsLimitedToWhatIsLeft() {
        ai = service(600);
        ai.complete("alice", ask("hi"));                                    // 150 used, 450 left
        ai.complete("alice", new AiGatewayService.Request("chat", null, List.of(Map.of("role", "user", "content", "hi")), 8000));
        assertThat(sent.get(1).maxTokens()).isEqualTo(450);
        assertThat(sent.get(1).system()).isEmpty();
    }

    @Test void rejectsBadInputBeforeCallingClaude() {
        var bad = List.of(
                new AiGatewayService.Request("chat", null, List.of(), null),
                new AiGatewayService.Request("chat", null, List.of(Map.of("role", "system", "content", "x")), null),
                new AiGatewayService.Request("chat", null, List.of(Map.of("role", "user", "content", List.of(Map.of("type", "tool_use")))), null),
                new AiGatewayService.Request("chat", null, List.of(Map.of("role", "user", "content", List.of(Map.of("type", "image",
                        "source", Map.of("type", "url", "url", "http://x"))))), null),
                new AiGatewayService.Request("chat", null, List.of(Map.of("role", "user", "content", "x".repeat(AiGatewayService.MAX_CHARS + 1))), null));
        for (var r : bad) assertThatThrownBy(() -> ai.complete("alice", r)).isInstanceOf(AiGatewayService.AiException.class);
        assertThat(sent).isEmpty();
        assertThat(rows).isEmpty();
    }

    @Test void imagesAreAcceptedAsBase64AndGoToOpus() {
        var img = Map.of("type", "image", "source", Map.of("type", "base64", "media_type", "image/png", "data", "iVBORw0KGgo="));
        var r = ai.complete("alice", new AiGatewayService.Request("vision", null,
                List.of(Map.of("role", "user", "content", List.of(Map.of("type", "text", "text", "build this"), img))), null));
        assertThat(r.model()).isEqualTo("claude-opus-5-5");
    }

    @Test void offUnlessEnabledWithAKey() {
        var lim = new AiGatewayService.Limits(1000, 5, 10000);
        var off = new AiGatewayService(false, "sk-ant-test", lim, repo, ledger, Clock.systemUTC(), p -> null);
        var noKey = new AiGatewayService(true, "", lim, repo, ledger, Clock.systemUTC(), p -> null);
        for (var s : List.of(off, noKey)) assertThatThrownBy(() -> s.complete("alice", ask("hi")))
                .isInstanceOfSatisfying(AiGatewayService.AiException.class, e -> assertThat(e.status).isEqualTo(404));
    }

    @Test void perMinuteLimit() {
        ai = service(1_000_000);
        for (int i = 0; i < AiGatewayService.PER_MINUTE; i++) ai.complete("carol", ask("hi"));
        assertThatThrownBy(() -> ai.complete("carol", ask("hi"))).hasMessageContaining("Too many requests");
    }

    @Test void toolLoopsJudgeTheUsersOwnWords() {
        var c = AiGatewayService.context(new AiGatewayService.Request("chat", null, List.of(
                Map.of("role", "user", "content", "book a table"),
                Map.of("role", "assistant", "content", "<tool_call>"),
                Map.of("role", "user", "content", "<tool_response>ok</tool_response>"),
                Map.of("role", "assistant", "content", "<tool_call>"),
                Map.of("role", "user", "content", "<tool_response>done</tool_response>")), null));
        assertThat(c.last()).isEqualTo("book a table");
        assertThat(ModelStrategy.pick(c).why()).isEqualTo("multi-step tool use");
    }
}
