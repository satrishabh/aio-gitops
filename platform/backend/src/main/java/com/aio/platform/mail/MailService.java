package com.aio.platform.mail;

import com.aio.platform.domain.MailPreference;
import com.aio.platform.repo.MailPreferenceRepo;
import jakarta.mail.internet.MimeMessage;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.MimeMessageHelper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.util.HtmlUtils;

/**
 * Opt-in product mail (DPDP Act 2023): nothing is sent without the user's recorded consent, every mail says why it
 * was sent and carries a one-click unsubscribe (RFC 8058), and withdrawing clears the stored email.
 * Off unless {@code AIO_MAIL_ENABLED=true} and an SMTP host ({@code SPRING_MAIL_HOST}) is configured.
 * Account mail (verification, password reset) is Keycloak's, not this.
 */
@Service
public class MailService {
    private static final Logger log = LoggerFactory.getLogger(MailService.class);
    static final Pattern EMAIL = Pattern.compile("[^@\\s]{1,64}@[^@\\s]{1,255}\\.[^@\\s]{2,}");
    public record Mail(String subject, String text) {}
    public record Preferences(boolean available, boolean productMails, String email, Instant consentedAt) {}

    private final boolean enabled;
    private final String from, publicUrl;
    private final MailPreferenceRepo prefs;
    private final Clock clock;
    private final Consumer<MimeMessage> sender;
    private final JavaMailSender mailer;
    private final SecureRandom random = new SecureRandom();

    @Autowired
    public MailService(@Value("${app.mail.enabled:false}") boolean enabled,
                       @Value("${app.mail.from:no-reply@sarvaikam.com}") String from,
                       @Value("${app.public-url:}") String publicUrl,
                       MailPreferenceRepo prefs, ObjectProvider<JavaMailSender> mailers) {
        this(enabled, from, publicUrl, prefs, Clock.systemUTC(), mailers.getIfAvailable());
    }

    MailService(boolean enabled, String from, String publicUrl, MailPreferenceRepo prefs, Clock clock, JavaMailSender mailer) {
        this.enabled = enabled && mailer != null;
        this.from = from;
        this.publicUrl = publicUrl == null ? "" : publicUrl.replaceAll("/+$", "");
        this.prefs = prefs;
        this.clock = clock;
        this.mailer = mailer;
        this.sender = mailer == null ? m -> {} : mailer::send;
    }

    public boolean available() { return enabled; }

    public Preferences preferences(String subject) {
        var p = subject == null ? Optional.<MailPreference>empty() : prefs.findById(subject);
        return new Preferences(enabled, p.map(x -> x.productMails).orElse(false), p.filter(x -> x.productMails).map(x -> x.email).orElse(null),
                p.filter(x -> x.productMails).map(x -> x.consentedAt).orElse(null));
    }

    /** Give or withdraw consent. Giving needs the verified email from the sign-in. */
    @Transactional
    public Preferences choose(String subject, String email, boolean productMails) {
        if (subject == null) throw new IllegalArgumentException("Sign in first.");
        MailPreference p = prefs.findById(subject).orElseGet(() -> { var n = new MailPreference(); n.subject = subject; return n; });
        if (productMails) {
            if (!enabled) throw new IllegalStateException("Email isn't set up on this AIO installation yet.");
            if (email == null || !EMAIL.matcher(email).matches()) throw new IllegalArgumentException("Your account has no verified email address.");
            if (!p.productMails || p.unsubscribeToken == null) p.unsubscribeToken = HexFormat.of().formatHex(bytes(24));
            p.productMails = true; p.email = email; p.consentedAt = clock.instant(); p.withdrawnAt = null;
        } else withdraw(p);
        prefs.save(p);
        return preferences(subject);
    }

    /** One-click unsubscribe from a mail link. Returns whether a subscription was found. */
    @Transactional
    public boolean unsubscribe(String token) {
        if (token == null || token.length() < 20) return false;
        return prefs.findByUnsubscribeToken(token).map(p -> { withdraw(p); prefs.save(p); return true; }).orElse(false);
    }

    /** Erase everything kept about this user's mail choices. */
    @Transactional
    public void forget(String subject) { if (subject != null) prefs.deleteById(subject); }

    private void withdraw(MailPreference p) {
        if (p.productMails) p.withdrawnAt = clock.instant();
        p.productMails = false; p.email = null; p.unsubscribeToken = null;
    }

    /**
     * Send one product mail of {@code kind} to a consenting user, at most once per kind per UTC day.
     * Returns false (and sends nothing) without consent or when mail is off. Never throws.
     */
    @Transactional
    public boolean notify(String subject, String kind, Mail mail) {
        if (!enabled || subject == null) return false;
        try {
            MailPreference p = prefs.findById(subject).orElse(null);
            if (p == null || !p.productMails || p.email == null) return false;
            LocalDate today = LocalDate.now(clock.withZone(ZoneOffset.UTC));
            if (today.equals(p.lastNoticeDay) && kind.equals(p.lastNoticeKind)) return false;
            p.lastNoticeDay = today; p.lastNoticeKind = kind;
            prefs.save(p);
            sender.accept(message(p.email, mail, publicUrl + "/api/mail/unsubscribe?t=" + p.unsubscribeToken));
            return true;
        } catch (Exception e) {
            log.warn("product mail {} not sent: {}", kind, e.toString());
            return false;
        }
    }

    MimeMessage message(String to, Mail mail, String unsubscribe) throws Exception {
        MimeMessage m = mailer.createMimeMessage();
        MimeMessageHelper h = new MimeMessageHelper(m, true, StandardCharsets.UTF_8.name());
        h.setFrom(from, "Sarvaikam");
        h.setTo(to);
        h.setSubject(mail.subject());
        String why = "You get this because you turned on product emails in Sarvaikam. Unsubscribe: " + unsubscribe
                + "\nQuestions or a complaint about your data: privacy@sarvaikam.com";
        String html = "<div style=\"font-family:-apple-system,Segoe UI,Roboto,sans-serif;font-size:15px;line-height:1.55;color:#1d1d1f;max-width:520px\">"
                + "<p style=\"font-weight:600;font-size:18px\">Sarvaikam</p>"
                + HtmlUtils.htmlEscape(mail.text()).replace("\n", "<br>")
                + "<p style=\"font-size:12px;color:#6e6e73;margin-top:28px\">You get this because you turned on product emails in Sarvaikam. "
                + "<a href=\"" + HtmlUtils.htmlEscape(unsubscribe) + "\" style=\"color:#6e6e73\">Unsubscribe</a> · "
                + "Questions or a complaint about your data: <a href=\"mailto:privacy@sarvaikam.com\" style=\"color:#6e6e73\">privacy@sarvaikam.com</a></p></div>";
        h.setText(mail.text() + "\n\n--\n" + why, html);
        m.setHeader("List-Unsubscribe", "<" + unsubscribe + ">");
        m.setHeader("List-Unsubscribe-Post", "List-Unsubscribe=One-Click");
        return m;
    }

    private byte[] bytes(int n) { byte[] b = new byte[n]; random.nextBytes(b); return b; }
}
