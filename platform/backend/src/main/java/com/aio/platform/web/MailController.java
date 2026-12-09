package com.aio.platform.web;

import com.aio.platform.mail.MailService;
import com.aio.platform.security.UserScope;
import java.util.Map;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.core.user.OAuth2User;
import org.springframework.web.bind.annotation.*;

/** The signed-in user's product-mail consent, and the public one-click unsubscribe. See docs/architecture/MAIL.md. */
@RestController
@RequestMapping("/api/mail")
public class MailController {
    private final MailService mail;

    public MailController(MailService mail) { this.mail = mail; }

    public record Choice(Boolean productMails) {}

    @GetMapping("/preferences")
    public MailService.Preferences get() { return mail.preferences(UserScope.subject()); }

    /** Consent is explicit: {"productMails": true} with the account's verified email; false withdraws it. */
    @PutMapping("/preferences")
    public ResponseEntity<?> choose(@RequestBody Choice c, @AuthenticationPrincipal OAuth2User user) {
        if (c == null || c.productMails() == null) return ResponseEntity.badRequest().body(Map.of("message", "Say productMails true or false."));
        Object verified = user == null ? null : user.getAttribute("email_verified");
        String email = user == null || Boolean.FALSE.equals(verified) || "false".equals(String.valueOf(verified)) ? null : user.getAttribute("email");
        try {
            return ResponseEntity.ok(mail.choose(UserScope.subject(), email, c.productMails()));
        } catch (IllegalStateException e) {
            return ResponseEntity.status(404).body(Map.of("message", e.getMessage()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("message", e.getMessage()));
        }
    }

    /** Forget this user's mail choice and address entirely. */
    @DeleteMapping("/preferences")
    public ResponseEntity<Void> forget() { mail.forget(UserScope.subject()); return ResponseEntity.noContent().build(); }

    /** The link in every product mail. GET shows a confirmation page; POST is RFC 8058 one-click from mail apps. */
    @GetMapping(value = "/unsubscribe", produces = MediaType.TEXT_HTML_VALUE)
    public String unsubscribePage(@RequestParam(name = "t", required = false) String t) {
        boolean done = mail.unsubscribe(t);
        return "<!doctype html><meta charset=utf-8><meta name=viewport content=\"width=device-width\"><title>Sarvaikam</title>"
                + "<body style=\"font-family:-apple-system,Segoe UI,Roboto,sans-serif;max-width:480px;margin:15vh auto;padding:0 20px;color:#1d1d1f\">"
                + "<h1 style=\"font-size:22px\">" + (done ? "You're unsubscribed" : "Nothing to unsubscribe") + "</h1><p>"
                + (done ? "You won't get Sarvaikam product emails any more, and we've deleted the email address kept for them. You can turn them on again in Sarvaikam's settings."
                        : "This link was already used or has been replaced by a newer email. You can check your choice in Sarvaikam's settings.")
                + "</p></body>";
    }

    @PostMapping("/unsubscribe")
    public ResponseEntity<Void> unsubscribeOneClick(@RequestParam(name = "t", required = false) String t) {
        mail.unsubscribe(t);
        return ResponseEntity.noContent().build();
    }
}
