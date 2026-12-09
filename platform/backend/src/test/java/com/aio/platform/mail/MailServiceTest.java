package com.aio.platform.mail;

import com.aio.platform.ai.AiGatewayService;
import com.aio.platform.domain.MailPreference;
import com.aio.platform.repo.MailPreferenceRepo;
import jakarta.mail.internet.MimeMessage;
import jakarta.mail.internet.MimeMultipart;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class MailServiceTest {
    final Map<String, MailPreference> rows = new HashMap<>();
    final List<MimeMessage> sent = new ArrayList<>();
    MailPreferenceRepo repo;
    Clock clock = Clock.fixed(Instant.parse("2026-12-08T10:00:00Z"), ZoneOffset.UTC);

    final JavaMailSenderImpl smtp = new JavaMailSenderImpl() {
        @Override public void send(MimeMessage m) { sent.add(m); }
    };

    @BeforeEach void setUp() {
        repo = mock(MailPreferenceRepo.class);
        when(repo.findById(anyString())).thenAnswer(i -> Optional.ofNullable(rows.get(i.<String>getArgument(0))));
        when(repo.save(any(MailPreference.class))).thenAnswer(i -> { MailPreference p = i.getArgument(0); rows.put(p.subject, p); return p; });
        when(repo.findByUnsubscribeToken(anyString())).thenAnswer(i -> rows.values().stream().filter(p -> i.getArgument(0).equals(p.unsubscribeToken)).findFirst());
        doAnswer(i -> rows.remove(i.<String>getArgument(0))).when(repo).deleteById(anyString());
    }

    MailService mail(boolean on) { return new MailService(on, "no-reply@sarvaikam.com", "https://app.sarvaikam.com/", repo, clock, smtp); }
    static MailService.Mail hello() { return new MailService.Mail("Hi", "Hello <there>"); }

    static String body(MimeMessage m) throws Exception {
        StringBuilder sb = new StringBuilder();
        collect(m.getContent(), sb);
        return sb.toString();
    }
    static void collect(Object c, StringBuilder sb) throws Exception {
        if (c instanceof MimeMultipart mp) for (int i = 0; i < mp.getCount(); i++) collect(mp.getBodyPart(i).getContent(), sb);
        else sb.append(c).append('\n');
    }

    @Test void nothingIsSentWithoutConsent() {
        var m = mail(true);
        assertThat(m.notify("alice", "allowance-near", hello())).isFalse();
        assertThat(sent).isEmpty();
        assertThat(m.preferences("alice").productMails()).isFalse();
    }

    @Test void consentRecordsWhenAndSendsWithAWorkingOneClickUnsubscribe() throws Exception {
        var m = mail(true);
        var p = m.choose("alice", "alice@example.com", true);
        assertThat(p.productMails()).isTrue();
        assertThat(p.consentedAt()).isEqualTo(Instant.parse("2026-12-08T10:00:00Z"));
        assertThat(m.notify("alice", "allowance-near", hello())).isTrue();
        assertThat(m.notify("alice", "allowance-near", hello())).isFalse();             // once a day per kind
        assertThat(m.notify("alice", "allowance-out", hello())).isTrue();
        MimeMessage msg = sent.get(0);
        String token = rows.get("alice").unsubscribeToken;
        assertThat(msg.getHeader("List-Unsubscribe")[0]).isEqualTo("<https://app.sarvaikam.com/api/mail/unsubscribe?t=" + token + ">");
        assertThat(msg.getHeader("List-Unsubscribe-Post")[0]).isEqualTo("List-Unsubscribe=One-Click");
        assertThat(body(msg)).contains("Hello &lt;there&gt;").contains("privacy@sarvaikam.com").contains("Unsubscribe");
        assertThat(sent.get(1).getHeader("List-Unsubscribe")[0]).contains(token);           // the same link keeps working
        assertThat(m.unsubscribe(token)).isTrue();
        assertThat(rows.get("alice").email).isNull();                                       // address deleted on withdrawal
        assertThat(rows.get("alice").withdrawnAt).isNotNull();
        assertThat(m.unsubscribe(token)).isFalse();
        assertThat(m.notify("alice", "allowance-out", hello())).isFalse();
    }

    @Test void consentNeedsMailSetUpAndAVerifiedAddress() {
        assertThatThrownBy(() -> mail(false).choose("alice", "alice@example.com", true)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> mail(true).choose("alice", null, true)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> mail(true).choose("alice", "not-an-email", true)).isInstanceOf(IllegalArgumentException.class);
        assertThat(mail(true).choose("alice", null, false).productMails()).isFalse();       // withdrawing always works
        assertThat(new MailService(true, "x@y.z", "", repo, clock, null).available()).isFalse();   // no SMTP host
    }

    @Test void forgetErasesEverything() {
        var m = mail(true);
        m.choose("alice", "alice@example.com", true);
        m.forget("alice");
        assertThat(rows).isEmpty();
    }

    @Test void allowanceMailsAtEightyPercentAndWhenUsedUp() {
        Instant reset = Instant.parse("2026-12-09T00:00:00Z");
        var a = (java.util.function.LongFunction<AiGatewayService.Allowance>) used -> new AiGatewayService.Allowance(used, 1000, Math.max(0, 1000 - used), reset, "week");
        assertThat(AllowanceMails.mailFor(new AiGatewayService.AllowanceUsed("a", a.apply(100), a.apply(500)))).isNull();
        assertThat(AllowanceMails.mailFor(new AiGatewayService.AllowanceUsed("a", a.apply(700), a.apply(850))).subject()).contains("80%");
        assertThat(AllowanceMails.mailFor(new AiGatewayService.AllowanceUsed("a", a.apply(850), a.apply(900)))).isNull();
        var out = AllowanceMails.mailFor(new AiGatewayService.AllowanceUsed("a", a.apply(900), a.apply(1200)));
        assertThat(out.subject()).contains("this week's");
        assertThat(out.text()).contains("1,000").contains("Wed 9 Dec, 00:00 UTC");
        var window = new AiGatewayService.Allowance(1200, 1000, 0, reset, "5h");   // the 5-hour window never mails
        assertThat(AllowanceMails.mailFor(new AiGatewayService.AllowanceUsed("a", a.apply(900), window))).isNull();
    }
}
