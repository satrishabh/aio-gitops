# Setting up the AIO GitHub App (per-user GitHub connections)

Stage 1 of [user GitHub connections](architecture/GITHUB-AND-DELIVERY.md): users connect their own GitHub account in
**Profile & settings → GitHub**, install the AIO app on their accounts or organizations, and AIO can list the
repositories that both they and the app can access. Until everything below is configured, the feature is off and
the panel says so. Existing projects keep using the platform token (`projects.source_credential = PLATFORM`); nothing
falls back from a user connection to the platform token.

## 1. Create the app (GitHub, by the owner)

GitHub → **Settings → Developer settings → GitHub Apps → New GitHub App** (for an organization-owned app: the
organization's **Settings → Developer settings**).

| Setting | Value |
|---|---|
| GitHub App name | e.g. `AIO by Sarvaikam` (the slug in its URL becomes `GITHUB_APP_SLUG`) |
| Homepage URL | `https://app.sarvaikam.com` |
| Callback URL | `https://app.sarvaikam.com/api/github/callback` (exactly; AIO sends this as `redirect_uri`) |
| Expire user authorization tokens | **on** (8-hour tokens with refresh; AIO refreshes them) |
| Request user authorization (OAuth) during installation | **off** (AIO starts authorization itself, with its own state and PKCE) |
| Enable Device Flow | off |
| Setup URL | `https://app.sarvaikam.com/` (where GitHub returns after an installation) |
| Redirect on update | on |
| Webhook | **Active**; URL `https://app.sarvaikam.com/api/webhooks/github-app`; secret: a new random value (`openssl rand -hex 32`), which becomes `GITHUB_APP_WEBHOOK_SECRET` |
| Repository permissions | **Metadata: read-only** (mandatory), **Contents: read-only** |
| Organization / account permissions | none |
| Subscribe to events | none needed (installation and authorization-revocation events are always sent) |
| Where can this app be installed | **Any account** if other users will connect their own accounts; *Only on this account* for a private pilot |

Keep the permissions minimal: later stages (repository creation, build checks) add **Administration: write** and
**Checks: write**, and every installation then has to approve the change.

After creating it: note the **Client ID**, and under **Client secrets** generate one. A private key is not needed for
stage 1.

## 2. Configure AIO

Secrets go into the existing runtime Secret (`aio-platform-runtime` in namespace `aio-platform`); all four are
optional for the chart, so the platform starts without them.

```sh
kubectl -n aio-platform patch secret aio-platform-runtime --type merge -p "{\"stringData\":{
  \"GITHUB_APP_CLIENT_SECRET\": \"<client secret>\",
  \"GITHUB_APP_WEBHOOK_SECRET\": \"<webhook secret>\",
  \"AIO_CREDENTIAL_KEY\": \"$(openssl rand -base64 32)\"}}"
```

Non-secret settings go into the platform values (`ops/portable/azure-native-aio-values.yaml`, `config:`):

```yaml
  GITHUB_APP_CLIENT_ID: Iv23li...
  GITHUB_APP_SLUG: aio-by-sarvaikam
```

`APP_PUBLIC_URL` must already be `https://app.sarvaikam.com` (it is). Roll out the platform; the panel then shows
**Connect GitHub**.

**The credential key** encrypts stored user tokens (AES-256-GCM). Losing it only means users connect again. To rotate:
move the current value to `AIO_CREDENTIAL_KEY_PREVIOUS` with `AIO_CREDENTIAL_KEY_PREVIOUS_ID: v1` (config), put a new
key in `AIO_CREDENTIAL_KEY` with `AIO_CREDENTIAL_KEY_ID: v2`, roll out; tokens are re-encrypted as they are used.

## 3. Check it

1. Profile & settings → **Connect GitHub** → authorize on GitHub → back in AIO the panel shows *Connected as @you*.
2. **Install on an account** → choose an account/organization and repositories → the panel lists the installation.
3. `GET /api/github/installations/<id>/repositories` (signed in) lists only repositories you and the app can access.
4. Disconnect → the panel shows *Connect GitHub* again, and the app's authorization is revoked on GitHub.
5. Audit log: `github.connect`, `github.disconnect`, `github.installation.*`.

## Notes

- **Sleeping AIO.** App webhooks are not routed through the Azure webhook buffer (its route covers
  `/api/webhooks/github/<project>` only), so a revocation sent while AIO sleeps can be lost. That is safe: the next use
  of a revoked token gets 401 from GitHub and AIO marks the connection revoked. To deliver those events reliably too,
  add the `/api/webhooks/github-app` path to the buffer (`ops/azure/webhook-buffer`).
- **What a connection does not grant:** no AIO role (community users stay community), no access to another user's
  projects, no registry or cluster access. Tokens are never sent to the browser or written to logs.
- **Not yet:** using the connection for project creation, cloning or repository creation (stage 2), and GitHub
  checks (stage 5).
