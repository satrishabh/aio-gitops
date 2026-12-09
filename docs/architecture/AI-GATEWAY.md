# AI gateway: platform-provided Claude for approved apps

**Status:** implemented and tested (2026-12-08); off by default. Builds on [API tokens](API-TOKENS.md).

Testers of the Sarvaikam assistant can use Claude without bringing their own key. The browser calls `POST /api/ai/messages` with their AIO sign-in. The platform calls Claude with **its** key (`ANTHROPIC_API_KEY`, the same one the AIO assistant uses), and that key never leaves the server.

## What it does

- **The server picks the model** from the request's context, so a client can't choose a pricier model (`ai/ModelStrategy.java`, the same rules as Sarvaikam's `modelstrategy.js`):

  | Context | Model · effort |
  | --- | --- |
  | Background tasks, small talk | Claude Haiku 5.5 · low |
  | Everyday questions | Claude Sonnet 5.5 · low |
  | Code, images, hard questions, long context, several tool steps | Claude Opus 5.5 · medium |
  | "Think carefully…", very long context | Claude Opus 5.5 · high |

  Opus and Sonnet retry a declined request on a server-side fallback model (`fallbacks: "default"`).
- **Each user has rolling allowances, like Claude's plans:** `AIO_AI_WINDOW_TOKENS` input plus output tokens in any `AIO_AI_WINDOW_HOURS` hours (default 50,000 in 5 hours, about 15 to 25 Sarvaikam messages), and `AIO_AI_WEEKLY_TOKENS` in any 7 days (default 300,000). The tighter one applies; usage frees up as the oldest request leaves the window, and `resetsAt` says when. `0` turns a limit off. Each answered request adds one row to `ai_usage_event` (subject, time, tokens): no prompts or replies. Rows older than 8 days are deleted daily, so the data kept is only what the weekly limit needs. `ai_usage` still keeps a per-day total. A request is refused (429, with `resetsAt`) once an allowance is used up, and a reply never gets more output than what's left. There's also a limit of 20 requests per minute per user.
- **Input checks:** user and assistant messages only, text and base64 images (JPEG, PNG, GIF, WebP) only, at most 200 messages, 8 images and about 400k characters. Output is capped at 8,192 tokens.
- **Who may use it:** every AIO tier (admin, business, community), through a portal session or an API token. With API tokens in read-only mode, `/api/ai/**` is the only path that accepts POST, because it changes nothing on the platform.

| Endpoint | |
| --- | --- |
| `POST /api/ai/messages` | `{task, system, messages[], maxTokens}` → `{text, model, tier, why, stopReason, inputTokens, outputTokens, allowance}` |
| `GET /api/ai/usage` | `{enabled, used, limit, remaining, resetsAt}` |

## Turning it on

1. Set `ANTHROPIC_API_KEY` in the platform Secret. It's already set if the AIO assistant is on.
2. Set `AIO_AI_GATEWAY_ENABLED=true`, and optionally `AIO_AI_WINDOW_TOKENS`, `AIO_AI_WINDOW_HOURS` and `AIO_AI_WEEKLY_TOKENS`.
3. Turn on [API tokens](API-TOKENS.md) so the Sarvaikam app can call it.

**Cost guide:** at the defaults, a user who uses the whole weekly 300k tokens on Opus (about 85% input) costs about $2 a week. On Sonnet it's about $0.9, and on Haiku about $0.05. Most requests go to Haiku or Sonnet.
