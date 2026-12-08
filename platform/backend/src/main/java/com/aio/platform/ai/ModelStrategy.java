package com.aio.platform.ai;

import java.util.List;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * Picks the Claude model and effort for one request from its context: Haiku for quick work, Sonnet for
 * everyday chat, Opus for code, images, long context, multi-step tool use and hard questions. The server
 * decides, so a client can't ask the platform for a pricier model. Same rules as the Sarvaikam browser app
 * (webapp/modelstrategy.js); keep them in step.
 */
public final class ModelStrategy {
    public enum Tier {
        QUICK("claude-haiku-5-5", "low"), EVERYDAY("claude-sonnet-5-5", "low"),
        DEEP("claude-opus-5-5", "medium"), HARD("claude-opus-5-5", "high");
        public final String model, effort;
        Tier(String model, String effort) { this.model = model; this.effort = effort; }
        /** Opus and Sonnet re-run a declined turn on a fallback model; Haiku has no server-side fallback. */
        public boolean serverFallback() { return !model.startsWith("claude-haiku"); }
    }

    /** What the rules look at: the task, the user's own last message (not tool output), sizes, images, tool rounds. */
    public record Context(String task, String last, long totalChars, boolean images, int toolRounds) {}

    public record Choice(Tier tier, String why) {}

    private record Rule(Tier tier, Function<Context, String> test) {}

    static final Pattern HARD_WORDS = Pattern.compile("\\b(debug|stack ?trace|traceback|exception|segfault|race condition|deadlock|prove|proof|derive|"
            + "architect(ure)?|system design|design (a|the)|refactor|optimi[sz]e|performance|complexity|security|vulnerab|threat model|migrat(e|ion)|"
            + "trade-?offs?|compare|analy[sz]e|analysis|strategy|plan (for|out|my)|step[- ]by[- ]step|root cause|why (does|is|did|do|won't|doesn't)|"
            + "contract|legal|tax|financial model)\\b", Pattern.CASE_INSENSITIVE);
    static final Pattern THINK_HARD = Pattern.compile("\\b(think (hard|carefully|deeply)|be thorough|in depth|in-depth|very carefully|exhaustive)\\b",
            Pattern.CASE_INSENSITIVE);
    static final Pattern CODE = Pattern.compile("```|\\b(function|const|let|class|def|import|return|public static|SELECT .* FROM)\\b[\\s\\S]*[;{}()]");
    static final Pattern SMALL_TALK = Pattern.compile("^(hi|hello|hey|namaste|thanks|thank you|ok(ay)?|cool|great|good (morning|night|evening)|bye)[\\s!.?]*$",
            Pattern.CASE_INSENSITIVE);

    static final List<Rule> RULES = List.of(
            new Rule(Tier.QUICK, c -> "fast".equals(c.task()) ? "background task" : null),
            new Rule(Tier.HARD, c -> THINK_HARD.matcher(c.last()).find() ? "asked for careful thinking" : c.totalChars() > 150_000 ? "very long context" : null),
            new Rule(Tier.DEEP, c -> "code".equals(c.task()) ? "code" : "vision".equals(c.task()) || c.images() ? "reading an image" : null),
            new Rule(Tier.DEEP, c -> CODE.matcher(c.last()).find() ? "code in the message" : HARD_WORDS.matcher(c.last()).find() ? "hard question" : null),
            new Rule(Tier.DEEP, c -> c.totalChars() > 40_000 ? "long context" : c.toolRounds() >= 2 ? "multi-step tool use" : c.last().length() > 1500 ? "long message" : null),
            new Rule(Tier.QUICK, c -> c.last().length() <= 40 && SMALL_TALK.matcher(c.last().strip()).matches() ? "small talk" : null),
            new Rule(Tier.EVERYDAY, c -> "everyday chat"));

    private ModelStrategy() {}

    public static Choice pick(Context c) {
        for (Rule r : RULES) {
            String why = r.test().apply(c);
            if (why != null) return new Choice(r.tier(), why);
        }
        return new Choice(Tier.EVERYDAY, "default");
    }
}
