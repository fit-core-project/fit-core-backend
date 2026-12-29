# Paid AI preflight contract

Real prepaid AI is only used after the private AI host says it is ready for that feature. The check runs before
every request quota, budget reservation and request record. If it does not clearly say yes, the backend refuses.

## 1. AI host -> what the backend calls

```
GET {AI_BASE_URL}/internal/ai/paid-readiness
X-FitCore-Internal-Token: <same token as the paid POST calls>
```

- Same private host as today's AI calls. The path is at the host root, **not** under `/api/ai`.
- Same header and same value (`FITCORE_AI_INTERNAL_TOKEN`) as the paid calls. The code spells it
  `X-Fitcore-Internal-Token`; HTTP header names are case-insensitive, so the AI host must compare them that way.
- No body, no query, no reservation or model headers. The call must not run a model or cost anything.

Expected answer, status exactly `200`:

```json
{"paidReady": true, "readyFeatures": ["ROUTINE", "DIET", "WORKOUT", "SUPPLEMENT"]}
```

| Field | Type | Rule |
|---|---|---|
| `paidReady` | JSON boolean | Must be literally `true`. `"true"` and `1` are refused. |
| `readyFeatures` | array of strings | Exact uppercase names. Unknown names are ignored. A non-string item refuses the whole answer. |

Other fields are ignored and never passed on. The body must be a single JSON object of at most 4 KB with no
duplicate keys.

### Transport

- One attempt. No retry, no redirect following, no caching between requests.
- The whole check is bounded to 3 seconds, including connection and body.
- Everything else means "not ready": 404 (an older AI host without this route), 401/403, any other non-200 status,
  a redirect, a timeout, a connection error, or an unreadable answer.

## 2. Which requests are checked

Only when `fit.trainer.cost.enabled=true` and `fit.trainer.cost.mode=PREPAID`.

| Public route | Must be in `readyFeatures` |
|---|---|
| `POST /api/ai/generate-routine` | `ROUTINE` |
| `POST /api/routines/generate` | `ROUTINE` |
| `POST /api/ai/parse-diet` | `DIET` |
| `POST /api/ai/parse-log` | `WORKOUT` (one model call, reserved as `WORKOUT`; `DIET` is not required) |
| `POST /api/ai/supplement-chat` | `SUPPLEMENT` |

`POST /api/ai/stt` uses no paid model and is not checked. Without prepaid mode nothing changes and the AI host is
not asked.

If prepaid is selected but its local approvals, amount or prices are incomplete, the same routes are refused with
`AI_NOT_READY` without asking the AI host. Before this change they used up one daily count and then failed with
`AI_PAID_UNAVAILABLE`.

## 3. Refusal the client sees

```
HTTP/1.1 503
Cache-Control: no-store

{"timestamp": null, "status": 503, "error": "SERVICE_UNAVAILABLE", "code": "AI_NOT_READY", "message": "..."}
```

- No fallback answer, no AI call, no request count, no budget reservation, no saved draft or quality record.
- No `Retry-After`. The reason is not disclosed.
- Login and account checks still come first (401, or 403 `AI_APPROVAL_REQUIRED`). A missing internal token or daily
  cap keeps the existing 503 `AI_PAID_UNAVAILABLE`.
- `AI_NOT_READY` can also appear for an invalid body, because the check runs before the body is read.

## 4. What the frontend can read

```
GET /api/v1/ai/readiness
Authorization: Bearer <user token>
```

```json
{"paidReady": true, "readyFeatures": ["ROUTINE", "DIET", "WORKOUT", "SUPPLEMENT"]}
```

- Signed-in active accounts only (401 anonymous, 403 inactive). `Cache-Control: no-store`.
- Always `200` with `{"paidReady": false, "readyFeatures": []}` when the AI host is not ready or cannot be
  confirmed, or prepaid mode is off or incomplete. No reason, host, token or status is included.
- `paidReady` is `true` only if at least one known feature is ready.
- It speaks only for prepaid AI. `false` with prepaid mode off does not mean the free-grant mode is closed.
- It does not include the caller's daily limit or the remaining balance. Those can still refuse a request with
  429 `AI_RATE_LIMIT` or 503 `AI_PAID_UNAVAILABLE`.
- It is a hint for the screen. Every paid request is checked again, so clients must still handle `AI_NOT_READY`.
- Public `GET /api/ai/health` is unchanged and has no `paidReady`. Unauthenticated callers cannot make the backend
  send the internal token.

## 5. Notes

- There is no operator override or bypass, by setting, role or header.
- One paid request makes one readiness call, reused only inside that request. The check comes before the per-minute
  limiter, so refused requests do not use up anyone's quota and are not throttled by it either.
- The check shares the 12 connections used for paid calls. While all of them are busy it cannot get one within a
  second and answers "not ready", so an overloaded backend refuses before spending a count.
- The AI host can still change its mind between the check and the paid call. That call is then handled as an ordinary
  AI failure, as before.
