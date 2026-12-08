package com.aio.platform.ai;

import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

/** Same table as the browser's modelstrategy.test.mjs: both sides must route alike. */
class ModelStrategyTest {
    static String pick(String task, String text) {
        var c = ModelStrategy.pick(new ModelStrategy.Context(task, text, text.length(), false, 0));
        return c.tier().name().toLowerCase() + ":" + c.tier().model + ":" + c.tier().effort;
    }

    @Test void tiers() {
        assertThat(pick("chat", "hi")).isEqualTo("quick:claude-haiku-5-5:low");
        assertThat(pick("chat", "Thanks!")).isEqualTo("quick:claude-haiku-5-5:low");
        assertThat(pick("fast", "hello")).isEqualTo("quick:claude-haiku-5-5:low");
        assertThat(pick("chat", "Suggest a name for my bakery in Pune")).isEqualTo("everyday:claude-sonnet-5-5:low");
        assertThat(pick("chat", "What's a good dal recipe for tonight?")).isEqualTo("everyday:claude-sonnet-5-5:low");
        assertThat(pick("chat", "Why does my login fail after deploy?")).isEqualTo("deep:claude-opus-5-5:medium");
        assertThat(pick("chat", "Compare Postgres and DynamoDB for my app")).isEqualTo("deep:claude-opus-5-5:medium");
        assertThat(pick("chat", "fix this:\n```js\nconst a = b(;\n```")).isEqualTo("deep:claude-opus-5-5:medium");
        assertThat(pick("code", "add a dark mode")).isEqualTo("deep:claude-opus-5-5:medium");
        assertThat(pick("chat", "Think carefully: plan my company's cloud migration")).isEqualTo("hard:claude-opus-5-5:high");
        assertThat(ModelStrategy.pick(new ModelStrategy.Context("chat", "summarise", 160_000, false, 0)).tier()).isEqualTo(ModelStrategy.Tier.HARD);
        assertThat(ModelStrategy.pick(new ModelStrategy.Context("chat", "what is this?", 20, true, 0)).why()).isEqualTo("reading an image");
    }
}
