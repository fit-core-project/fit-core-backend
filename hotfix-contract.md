# Hotfix contract: individual AI quota of the owner and the sandbox personas

Base `6fa234a`, branch `feature/owner-quota-1229`, 2026-12-29. No migration, no new setting, no new endpoint.

## 1. Who gets which individual limit

| `quotaScope` | Who | Individual daily total, per-feature count, per-user rolling limit | Counted under |
| --- | --- | --- | --- |
| `MASTER` | The verified owner, without the sandbox header | **not enforced**, still counted per day | the owner's own user ID |
| `SANDBOX` | The owner acting as `TRAINER` or `MEMBER_1` to `MEMBER_10` | standard, separate for each persona | that persona's permanent synthetic user ID |
| `ACCOUNT` | Everyone else, including delegated admins | standard, as before | their own user ID |

**Verified owner** is the existing `TrainerAccess.activeOwner`, checked against the database on every request:

- the account is active and its role is `ADMIN`, and
- the configured master Kakao identity is linked to it now, and
- the token names a social login that is still linked to it.

If any of these is missing, the same person is `ACCOUNT` with the standard limits. An old token without a social login, a
lowered role and a disabled master setting are all ordinary. As everywhere else, a Google or Naver login that the owner
explicitly linked counts as the owner's login.

## 2. What never changes, for the owner too

- Global caps: `ai.paid.global-per-day` (database) and `ai.limits.global-per-minute` / `global-per-day` (rolling, JVM).
- The money budget: reservation, pools, prepaid ledger, dispatch claims, settlement. No overage.
- Sign-in, account status, feature switches, AI readiness, one AI call per request.
- Error codes and statuses: 429 `AI_RATE_LIMIT`, 503 `AI_PAID_UNAVAILABLE`, 503 `AI_NOT_READY`, 403 `AI_APPROVAL_REQUIRED`.
- A persona still needs the real owner to be active as well as itself.

## 3. Counts already stored

- Nothing is rewritten, moved or deleted. An owner at 5/5 today can call again at once, and the count goes on to 6.
- Earlier sandbox use stays on the owner's rows. Personas start today from their own rows, which are empty.
- The owner's calls are still counted. If the login stops being the verified owner, those counts apply at once.
- Sandbox reset keeps every persona's counts. Switching persona changes whose count is used and refills none.

## 4. `GET /api/trainer/ai-budget/me`

Two fields are added. Nothing is removed, renamed or changed in type.

```json
{
  "approved": true, "enabled": true, "dayKst": "2026-12-29",
  "limits": [{"feature": "ROUTINE", "limit": 5, "used": 5, "remaining": 5}],
  "blockReason": null,
  "unlimited": true,
  "quotaScope": "MASTER"
}
```

- `unlimited` (boolean, always present): `true` only for `MASTER`.
- `quotaScope` (string, always present): `MASTER`, `SANDBOX` or `ACCOUNT`.
- `limits` always has all five features. **Counts are per role**: they belong to whoever the request acts as. Without the
  header they are the owner's; with `X-FitCore-Sandbox: MEMBER_1` they are that persona's. To show several, call once each.
- When `unlimited` is `true`, `used` is the real count and `limit` is the standard number for reference only. `remaining`
  always equals `limit`, never 0, so a client that does not know `unlimited` yet does not block the owner. **Do not compute
  `limit - used`** and do not show a limit.
- `blockReason` for `MASTER` is `AI_RATE_LIMIT` only when the global daily cap is reached.

## 5. File scope

Production, all under `src/main/java/com/fitcore/api/`:

- `domain/trainer/paid/`: `PaidAiGate`, `PaidAiLedger`, `PaidAiUsage`, `PaidAiFeature` (comment only)
- `infrastructure/ai/AiRequestLimiter`
- `global/auth/SandboxPrincipal`, `domain/trainer/sandbox/OwnerSandboxService` (comments only)

Tests: `PaidAiGateTest`, `PaidAiIntegrationTest`, `AiRequestLimiterTest`, `SandboxFilterTest`, `OwnerSandboxAiUsageTest`,
`SandboxPaidSupport`, new `OwnerQuotaTest`. Documents: this file and section 5 of `contract.md`.
