package com.aio.platform.mail;

import com.aio.platform.ai.AiGatewayService;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * Product mail about the weekly Sarvaikam AI allowance, only for users who opted in: one when 80% is used and one when
 * it runs out, each at most once a day. Sent off the request thread, so answers are never slowed down.
 */
@Component
public class AllowanceMails {
    static final double NEAR = 0.8;
    private final MailService mail;

    public AllowanceMails(MailService mail) { this.mail = mail; }

    @EventListener
    public void on(AiGatewayService.AllowanceUsed e) {
        MailService.Mail m = mailFor(e);
        if (m != null && mail.available()) Thread.ofVirtual().start(() -> mail.notify(e.subject(), e.after().remaining() <= 0 ? "allowance-out" : "allowance-near", m));
    }

    /** Mails only about the weekly allowance: the 5-hour window frees up too often to be worth an email. */
    static MailService.Mail mailFor(AiGatewayService.AllowanceUsed e) {
        if (!"week".equals(e.after().period())) return null;
        long limit = e.after().limit(), near = (long) Math.ceil(limit * NEAR);
        String reset = DateTimeFormatter.ofPattern("EEE d MMM, HH:mm 'UTC'").withZone(ZoneOffset.UTC).format(e.after().resetsAt());
        if (e.before().remaining() > 0 && e.after().remaining() <= 0)
            return new MailService.Mail("You've used this week's Sarvaikam AI allowance",
                    "You've used all " + String.format("%,d", limit) + " tokens of this week's Sarvaikam AI allowance.\n\n"
                    + "It starts freeing up on " + reset + ". Until then Sarvaikam uses your own API keys if you added any (🔑 API keys).");
        if (e.before().used() < near && e.after().used() >= near && e.after().remaining() > 0)
            return new MailService.Mail("80% of this week's Sarvaikam AI allowance used",
                    "You've used " + String.format("%,d", e.after().used()) + " of " + String.format("%,d", limit)
                    + " tokens of this week's Sarvaikam AI allowance.\n\nIt starts freeing up on " + reset + ".");
        return null;
    }
}
