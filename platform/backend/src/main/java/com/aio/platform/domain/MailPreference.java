package com.aio.platform.domain;

import jakarta.persistence.*;
import java.time.Instant;
import java.time.LocalDate;

/** A user's choice about product mail. Email kept only while {@link #productMails} is on. */
@Entity
@Table(name = "mail_preferences")
public class MailPreference {
    @Id public String subject;
    public String email;
    public boolean productMails;
    public Instant consentedAt;
    public Instant withdrawnAt;
    public String unsubscribeToken;
    public LocalDate lastNoticeDay;
    public String lastNoticeKind;
}
