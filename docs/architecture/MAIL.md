# Product mail (opt-in)

AIO can email users who **chose** to get product mail. The first mails are about the Sarvaikam AI daily allowance:
one when 80% is used and one when it has run out, each at most once a day. Account mail (email verification,
password reset) is sent by Keycloak, not by this.

## Consent (DPDP Act 2023)

- **Off unless the user opts in.** `PUT /api/mail/preferences {"productMails": true}` records the consent time and
  the account's verified email address. Without a verified email, consent is refused.
- **Easy to withdraw.** `{"productMails": false}`, or the one-click unsubscribe link in every mail
  (`List-Unsubscribe` and `List-Unsubscribe-Post`, RFC 8058). Withdrawing deletes the stored address and the
  unsubscribe token, and records when it happened.
- **Erasure.** `DELETE /api/mail/preferences` removes the user's row entirely.
- **Every mail** says why it was sent and gives a contact for questions and complaints (`privacy@sarvaikam.com`).
- **Minimal data.** The table `mail_preferences` holds the subject, the address while consented, the consent and
  withdrawal times, the unsubscribe token, and the last notice sent. Nothing about the mail's contents is stored.

`GET /api/mail/unsubscribe?t=…` is public: the random 48-hex-character token from the mail is the credential. It
shows a confirmation page. Mail apps' one-click requests use POST.

## Setup (off by default)

```
AIO_MAIL_ENABLED=true
AIO_MAIL_FROM=no-reply@sarvaikam.com
SPRING_MAIL_HOST=smtp.resend.com            # or smtp.hostinger.com
SPRING_MAIL_PORT=587                        # Hostinger: 465 with AIO_MAIL_SSL=true AIO_MAIL_STARTTLS=false
SPRING_MAIL_USERNAME=resend                 # Hostinger: the full mailbox address
SPRING_MAIL_PASSWORD=...                    # in the runtime Secret (aio-platform-runtime), never in config
```

Mail goes only to users who opted in. `APP_PUBLIC_URL` must be set, because unsubscribe links are built from it.
Without an SMTP host there is no mail sender, so product mail stays off even with `AIO_MAIL_ENABLED=true`. The SMTP
server's health is left out of `/actuator/health`, so a mail outage can't restart the platform.
