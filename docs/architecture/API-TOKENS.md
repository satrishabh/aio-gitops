# API tokens for approved apps

**Status:** implemented and tested (2026-12-08); off by default.

Apps that sign the user in to the same Keycloak realm (`aio`) can call the AIO API with the user's access token instead of a portal session. The first such app is the **Sarvaikam assistant** (`https://satrishabh.github.io/sarvaikam-assistant/`). It can list projects, read CI runs and logs, and explain failures in its chat.

```
Browser app ──(Keycloak login, PKCE)──► profile.sarvaikam.com/realms/aio
     │  Authorization: Bearer <access token>
     ▼
AIO /api/**  ── api-token chain: verify → same policy → same role rules → read-only → handlers
```

## What is checked

| Check | Where |
| --- | --- |
| The signature uses the realm's keys; the issuer is `OIDC_ISSUER_URI`; the token hasn't expired | `ApiTokenSecurityConfig.decoder` |
| The audience contains `aio-platform` | `ApiTokenSecurityConfig.validator` |
| The token was issued to an approved client (`azp` is in `AIO_API_TOKEN_CLIENTS`) | `ApiTokenAuthentication` |
| Same `ALLOWED_USERS` / `ALLOWED_ROLES` as portal sign-in. Fails closed. | `AioAccessPolicy` (shared with `ProfileOidcUserService`) |
| Same tiers from `aio-platform` client roles, and the same URL rules | `AioAccessPolicy.authorities`, `SecurityConfig.apiRules` |
| Same project ownership: `issuer\|sub` is the same as the portal's | `UserScope` (unchanged) |
| A suspended user is refused | `SuspendedSessionFilter` (reused) |
| Apps in `AIO_API_TOKEN_OPEN_SIGNUP_CLIENTS` (e.g. `sarvaikam-assistant`): a user who signed up and verified their email but has no AIO role gets `APP_USER`, which allows only the AI gateway (with its 5-hour and weekly limits), their own workspace and their email choice. The portal, projects and everything else still need an approved role. Needs `email_verified` in the access token (Keycloak's default `email` scope adds it). | `ApiTokenAuthentication` |
| Read-only unless `AIO_API_TOKENS_READ_ONLY=false`: only GET and HEAD | `apiTokenChain` |
| Clients in `AIO_API_TOKEN_WRITE_CLIENTS` (such as `aio-helper`) may also create a project from a template (`POST /api/templates/create`) and start a build (`POST /api/projects/{id}/runs`, which deploys to dev). No delete, promote, scale or prod. The user's own role still applies, so a community user still can't create. | `ApiTokenSecurityConfig.sandboxWrite` |
| Cross-origin calls only from `AIO_API_TOKEN_ORIGINS`. No cookies, and no session is created. | `ApiTokenSecurityConfig.cors` |

Requests without a bearer token, and `/api/webhooks/**`, are untouched: they go through the portal chain exactly as before. CSRF protection doesn't apply to the token chain, because browsers never attach bearer tokens automatically.

## Turning it on

1. **Keycloak, realm `aio`:** import the public client `sarvaikam-assistant`. The file is [`deploy/keycloak-client-sarvaikam-assistant.json`](https://github.com/satrishabh/sarvaikam-assistant/blob/main/deploy/keycloak-client-sarvaikam-assistant.json) in the Sarvaikam repository. It includes an *audience* mapper that adds `aio-platform` to its access tokens. Users keep their `aio-platform` client roles.
2. **Platform settings:** set these in the Helm values or the platform Secret.

   | Variable | Value |
   | --- | --- |
   | `AIO_API_TOKENS_ENABLED` | `true` |
   | `AIO_API_TOKEN_ORIGINS` | `https://satrishabh.github.io` |
   | `AIO_API_TOKEN_CLIENTS` | `sarvaikam-assistant` (the default) |
   | `AIO_API_TOKENS_READ_ONLY` | `true` (the default). Set `false` only when approved apps may start builds and deploys. They still need the business tier, as in the portal. |
   | `AIO_API_TOKEN_WRITE_CLIENTS` | empty (the default). `aio-helper` to let the AIO Helper start sandboxes; also add it to `AIO_API_TOKEN_CLIENTS`. |
   | `AIO_API_TOKEN_OPEN_SIGNUP_CLIENTS` | empty (the default). `sarvaikam-assistant` to let anyone who signs up use Sarvaikam AI and sync, like learn.sarvaikam.com; the portal stays approval-only. |

3. **Roll out:** deploy as usual (`docs/AIO-CVE-FIX-RELEASE-2026-11-19.md`). Check it with `curl -H "Authorization: Bearer $TOKEN" https://<aio>/api/me`.

**To turn it off:** set `AIO_API_TOKENS_ENABLED=false`, or remove the client from `AIO_API_TOKEN_CLIENTS`. Bearer calls then get 401.

## Risks

- A token stolen from the app's browser storage works for up to its lifetime (Keycloak's access-token lifespan, 5 minutes by default). Refresh tokens are held by the app. Keep **read-only** on until deploy-from-chat is needed, and keep Keycloak's SSO session limits short.
- Every approved app is trusted to the same degree as the portal for that user. Add clients to `AIO_API_TOKEN_CLIENTS` deliberately.
