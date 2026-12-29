# CONTRACT29 - invitations (V39)

Base path `/api/v1/invitations`. JSON only, all times ISO-8601 UTC, every response `Cache-Control: no-store`.
Exists only when `fit.trainer.enabled=true` (otherwise 404). Login = the usual `Authorization: Bearer`.

## Kinds

| `kind` | issued by | uses | lifetime | effect of claiming |
|---|---|---|---|---|
| `TRAINER` | owner only (delegated admins cannot) | one | 7 days | claimant becomes a trainer, capacity 10 if never set |
| `MEMBER` | active trainer | one | 7 days | claimant is linked to the trainer immediately, within capacity |
| `APPLICATION` | active trainer | reusable QR | until rotated or revoked | creates a `PENDING` application the trainer must approve |

- No kind ever grants ADMIN. Admin invitations are a separate module and their codes are not accepted here.
- `code` is 43 URL-safe characters (256 random bits), case-sensitive, sent exactly as received.
- `url` is `{app.frontend-url}/invite#code={code}`. The code is in the fragment so it never reaches server or proxy logs.
  FE must send it in a request **body**, never in a path or query string.
- A revoked, used, expired or replaced code never works again. So does every code of an issuer whose role or status changed.

## Routes

| | method + path | who |
|---|---|---|
| 1 | `POST /api/v1/invitations/preview` | **public** (needs wiring, below) |
| 2 | `POST /api/v1/invitations` | owner / trainer |
| 3 | `GET /api/v1/invitations` | owner / trainer |
| 4 | `DELETE /api/v1/invitations/{invitationId}` | issuer |
| 5 | `GET /api/v1/invitations/application-qr` | trainer |
| 6 | `POST /api/v1/invitations/application-qr` | trainer |
| 7 | `DELETE /api/v1/invitations/application-qr` | trainer |
| 8 | `POST /api/v1/invitations/claim` | logged-in member |
| 9 | `GET /api/v1/invitations/pending` | logged-in member |
| 10 | `POST /api/v1/invitations/{invitationId}/accept` | logged-in member |

### 1. Preview (public, does not use the code)
Request `{"code":"..."}` -> 200
```json
{"kind":"MEMBER","inviterName":"Coach A","expiresAt":"2027-01-05T03:00:00Z"}
```
`expiresAt` is null for `APPLICATION`. `inviterName` is the trainer's nickname, or `Fit Core` for `TRAINER`.

### 2. Issue a one-use link
Request `{"kind":"TRAINER"}` or `{"kind":"MEMBER"}` -> 201. `code` and `url` are shown only here.
```json
{"invitationId":"uuid","kind":"MEMBER","code":"...","url":"https://.../invite#code=...","expiresAt":"..."}
```

### 3. List my one-use links (newest first, up to 50, no codes)
200
```json
[{"invitationId":"uuid","kind":"MEMBER","status":"ACTIVE","createdAt":"...","expiresAt":"..."}]
```
`status`: `ACTIVE` | `CLAIMED` (signed up, consent still missing) | `COMPLETED` | `REVOKED` | `EXPIRED`.

### 4. Revoke
204, also when already revoked. 409 `INVITATION_ALREADY_USED` when `COMPLETED`. A `CLAIMED` one can still be revoked.

### 5-7. Application QR
GET / POST return 200 / 201. FE renders `url` as the QR image. POST always makes a new QR and permanently kills the old one.
GET without a QR is 404 `INVITATION_NOT_FOUND`. DELETE is 204 and repeatable.
```json
{"invitationId":"uuid","code":"...","url":"https://.../invite#code=...","createdAt":"..."}
```

### 8. Claim (all three kinds)
Request `{"code":"...","serviceConsentVersion":"2026-12-29.2"}` -> 200
```json
{"result":"MEMBER_LINKED","reauthenticate":false,
 "membership":{"applicationId":"uuid","status":"ACTIVE","partnerAlias":"Coach A","linkId":"uuid","createdAt":"..."}}
```
| `kind` | `result` | `membership` | `reauthenticate` |
|---|---|---|---|
| `TRAINER` | `TRAINER_GRANTED` | null | **true** - every session of this account has ended, log in again |
| `MEMBER` | `MEMBER_LINKED` | `ACTIVE` | false |
| `APPLICATION` | `APPLICATION_PENDING`, or `MEMBER_LINKED` if already linked | `PENDING` / `ACTIVE` | false |

- `serviceConsentVersion` is only for `MEMBER` and `APPLICATION`, and only when the member has no valid SERVICE consent.
  Send it only after the member accepted the notice from `GET /api/trainer/privacy/consents` (purpose `SERVICE`), using
  the `version` returned there. The consent is recorded in the same transaction, so it is not kept if the claim fails.
  Omit it when consent already exists.
- Already linked to that trainer: returns the existing link and does **not** use the code.
- Repeating a successful `MEMBER` claim with the same account returns the same link while it is still active.

### 9-10. Finishing after signup
A person who signed up with a `MEMBER` code has no SERVICE consent yet, so signup only reserves the invitation for them.
After login, FE calls `GET /pending`:
```json
[{"kind":"MEMBER","invitationId":"uuid","inviterName":"Coach A","expiresAt":"..."}]
```
Show the consent notice, then `POST /{invitationId}/accept` with `{"serviceConsentVersion":"..."}` -> same body as claim.
At least 24 hours are left to finish after signup. The reservation does not hold a seat against the trainer's own approvals.

For an `APPLICATION` code, signup creates an account-bound pending invitation. After login use the same pending + accept calls. Never save a QR or one-use secret in browser storage. Acceptance submits an application for trainer approval.

Approval of applications uses the existing API, unchanged: `GET /api/trainer/members`,
`POST /api/trainer/members/{applicationId}/approve|reject`.

## Errors

`{"status":404,"error":"NOT_FOUND","code":"INVITATION_INVALID","message":"..."}`. Branch on `code`, not `message`.

| status | `code` | when |
|---|---|---|
| 400 | `C001` | missing or unsupported `kind`, malformed JSON |
| 401 | (empty body) | not logged in |
| 403 | `ACCOUNT_ACCESS_DENIED` / `U004` | wrong role, or an owner, admin or trainer claiming. The code is not used |
| 403 | `SANDBOX_*` | any request made as a sandbox account |
| 404 | `INVITATION_INVALID` | missing, malformed, unknown, expired, revoked, used or replaced code. Deliberately one answer |
| 404 | `INVITATION_NOT_FOUND` | id is not mine, or no QR |
| 409 | `INVITATION_ALREADY_USED` | revoking a completed invitation |
| 409 | `TRAINER_SERVICE_CONSENT_REQUIRED` | consent missing and no `serviceConsentVersion` sent |
| 409 | `HTTP_409` | `serviceConsentVersion` is not the current notice version, reload the notice |
| 409 | `TRAINER_CAPACITY_FULL` / `TRAINER_CAPACITY_NOT_SET` | no seat. The code is not used, retry later |
| 429 | `TRAINER_RATE_LIMIT` | `Retry-After` header in seconds. Issue and QR: 10/min, 50/day. Claim and accept: 10/min, 60/day. Shared with the existing join codes |
| 429 | `HTTP_429` | consent granted too many times today (existing consent limit) |

## Signup wiring (auth worker)

Spring bean `signupInvitation` (`com.fitcore.api.domain.trainer.invitation.SignupInvitation`), always present:

```java
public void claim(String code, String userId)
```

- Call it once, for a **new** account only, inside the signup transaction and after the user row exists.
  It joins that transaction and refuses to run without one.
- It throws `InvitationException` (`getStatus()`, `getCode()`) for a bad code (null included), `MembershipException` when
  the trainer has no seat, and `BusinessException` (`U004`) when the account is the owner's or not a plain member.
  Do not swallow any of them: the transaction is already rollback-only, so no account is created and the code stays
  unused. In `CustomOAuth2UserService` rethrow as `OAuth2AuthenticationException`.
- With `fit.trainer.enabled=false` every code is refused with `InvitationException`. Do not call it without a code.
- `TRAINER`: the new account is a trainer when it returns. `MEMBER`: reserved, see 9-10. `APPLICATION`: pending, see 9-10.

## Integration

1. `SecurityConfig`: `requestMatchers(HttpMethod.POST, "/api/v1/invitations/preview").permitAll()`.
   It is the only public route. The security filter permits this preview without a login.
2. Auth worker: carry the code through OAuth and call `signupInvitation.claim`.
3. FE: page `/invite` reading `#code=`.
4. Sandbox: `/api/v1/invitations/**` is intentionally not in `SandboxFilter`'s allowed list. Keep it out.
