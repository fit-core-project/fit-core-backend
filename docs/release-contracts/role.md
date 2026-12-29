# Delegation, MFA and view mode: backend contract

Base `bd3db53`, 2026-12-29. Migration `V41__delegation_access.sql` (new tables only). No new setting, no new dependency,
`SecurityConfig` unchanged.

The owner invites one email address to one grant. The invited person signs in, enters the one-time token, sets up an
authenticator app and gets that grant. **Signing up, even with the invited email, gives nothing.** A grant never changes
the account's role, data, links or consents.

| Grant | What it opens |
| --- | --- |
| `RESEARCHER` | Only routes that ask `researchGuard` |
| `OPERATOR` | Only routes that ask `operatorGuard`, and the `ADMIN` view mode |

Neither grant opens any existing route: `/api/admin/**`, `/api/dev/**` and `/api/v1/admin/**` answer 403 to both (section 6).

All times are UTC ISO-8601. Every response here is `Cache-Control: no-store`. Errors have the usual body
`{"status","error","code","message"}`; a 401, or a 403 from the path rule itself, has an empty body or code `U003`.

## 1. Owner: `/api/v1/admin/delegation`

Owner login only. Delegates, including accounts with the older `ADMIN` role, get 403.

### `GET /api/v1/admin/delegation` → 200

```json
{
  "grants": [{
    "grantId": "7b0c...", "accountId": "385c...", "nickname": "kim", "maskedEmail": "ki***@example.com",
    "grantType": "RESEARCHER", "active": true, "grantedAt": "2026-12-29T07:41:00Z"
  }],
  "invites": [{
    "inviteId": "91d2...", "maskedEmail": "le***@example.com", "grantType": "OPERATOR",
    "createdAt": "2026-12-29T07:41:00Z", "expiresAt": "2026-12-30T07:41:00Z", "expired": false
  }]
}
```

- `nickname` can be null. Used and cancelled invites are not listed; the audit has them.
- `active: false` means the grant no longer works because the account was suspended or its role changed. It never comes
  back by itself: invite again, or revoke it to remove it from the list.

### `POST /api/v1/admin/delegation/invites` → 201

Request `{"email": "lee@example.com", "grantType": "OPERATOR"}`; `grantType` is exactly `OPERATOR` or `RESEARCHER`.

```json
{"inviteId": "91d2...", "inviteToken": "<64 hex characters>", "maskedEmail": "le***@example.com",
 "grantType": "OPERATOR", "expiresAt": "2026-12-30T07:41:00Z"}
```

- **`inviteToken` is shown this once.** The server stores only its hash and **sends no email**: the owner passes it on.
- Valid 24 hours, for one use. A new invite for the same email and grant cancels the earlier one.
- Put the token in the URL **fragment** (`/delegation/accept#<token>`), never in a path or query, so it stays out of logs.

### The rest

| Request | Success | Errors |
| --- | --- | --- |
| `DELETE /api/v1/admin/delegation/invites/{inviteId}` | 204 | 404 `INVITE_NOT_FOUND` |
| `DELETE /api/v1/admin/delegation/grants/{grantId}` | 204, effective on the next request | 404 `GRANT_NOT_FOUND` |
| `GET /api/v1/admin/delegation/audit?page=0&size=20` | 200 `{"content": [...], "totalElements": 3}` | |

`size` is 1 to 50. Newest first. An audit item:

```json
{"auditId": "12", "action": "GRANT_ACTIVATED", "grantType": "OPERATOR", "inviteId": "91d2...",
 "actorId": "385c...", "targetId": "385c...", "createdAt": "2026-12-29T07:41:00Z"}
```

`action`: `INVITE_CREATED`, `INVITE_CANCELLED`, `GRANT_ACTIVATED`, `GRANT_REVOKED`, `MFA_VERIFIED`, `MFA_LOCKED`. `grantType`,
`inviteId`, `actorId` and `targetId` can be null. There is no email or IP in the audit.

## 2. Invited person: activation

| Step | Request | Login |
| --- | --- | --- |
| 1 | `POST /auth/delegation/preview` `{"inviteToken"}` | **public** |
| 2 | Email signup with the 64-hex invitation, or sign in and link the verified invited email. Reopen the original invitation after login. Never store the secret in browser storage. | |
| 3 | `POST /api/v1/auth/delegation/enroll` `{"inviteToken"}` | required |
| 4 | `POST /api/v1/auth/delegation/activate` `{"inviteToken", "code"}` | required |

Step 1 is under `/auth/` and not `/api/v1/`, because that prefix is already public and `SecurityConfig` stays as it is.
**The BFF must forward this one path.** It changes nothing and is optional.

Preview → 200 `{"grantType": "OPERATOR", "maskedEmail": "le***@example.com", "expiresAt": "..."}`

Enroll → 200. It does not use up the invite and can be repeated; each call replaces the secret, so show the last one.

```json
{"enrolled": false, "secret": "<32 base32 characters>", "otpauthUri": "otpauth://totp/...", "issuer": "FitCore"}
```

`enrolled: true` with `secret` and `otpauthUri` null: this account already has a working grant and an authenticator. Ask for
its code. Draw the QR code in the browser; do not send `otpauthUri` to an image service.

Activate → 200 `{"grantType": "OPERATOR", "mfaVerifiedUntil": "2026-12-29T15:41:00Z"}`. It uses up the invite, and this login
counts as verified already.

| Status | code | When |
| --- | --- | --- |
| 400 | `C001` | Missing or malformed field |
| 400 | `MFA_CODE_INVALID` | Wrong, expired or already used code. The invite still works |
| 403 | `INVITE_EMAIL_MISMATCH` | Signed in with another email. Sign in with the invited one |
| 403 | `REAUTH_REQUIRED` | A login from before login sessions. Sign in again |
| 404 | `INVITE_INVALID` | Unknown, used, cancelled or replaced, or its owner is no longer the owner |
| 409 | `MFA_NOT_ENROLLED` | Activate before enroll |
| 410 | `INVITE_EXPIRED` | More than 24 hours old |
| 429 | `MFA_LOCKED` | 5 wrong codes. `Retry-After` has the seconds, at most 900 |
| 503 | `DELEGATION_BUSY` | Nothing changed. Retry |

## 3. MFA challenge

`POST /api/v1/auth/delegation/challenge` `{"code": "123456"}` → 200 `{"mfaVerifiedUntil": "2026-12-29T15:41:00Z"}`

- Needed once per login, then every **8 hours**. It belongs to that one login: refreshing the token keeps it, another
  browser or a new login needs its own.
- Errors: `MFA_CODE_INVALID`, `MFA_LOCKED`, `REAUTH_REQUIRED`, `MFA_NOT_ENROLLED`, `DELEGATION_BUSY` as above, and 403
  `DELEGATION_REQUIRED` without a working grant.
- A code works once. After activation the next code comes up to 30 seconds later.
- There are no recovery codes. **Lost authenticator:** the owner revokes the grants and invites again.
- **The owner is never asked for MFA** for anything the owner can do today.

## 4. View mode: `/api/v1/auth/mode`

`GET` → 200, `PUT {"mode": "MEMBER"}` → 200, both with the same body. `mode` is exactly `MEMBER`, `TRAINER` or `ADMIN`.

```json
{
  "mode": "MEMBER",
  "availableModes": ["MEMBER", "TRAINER", "ADMIN"],
  "accountRole": "MEMBER",
  "owner": false,
  "grants": ["OPERATOR"],
  "mfa": {"required": true, "verified": true, "verifiedUntil": "2026-12-29T15:41:00Z"},
  "access": {"trainer": false, "admin": false, "operator": true, "research": false}
}
```

- **The mode only chooses screens. It never gives or removes permission**, and no API reads it. `access` says which route
  families accept this login now; hide what is false. `access.trainer` and `access.admin` are the existing trainer routes
  and `/api/admin/**`.
- `availableModes` is every mode up to the highest one: `ADMIN` for the owner, an existing delegated admin, or an `OPERATOR`
  whose MFA is verified; `TRAINER` for a trainer; otherwise `MEMBER`. `RESEARCHER` raises nothing.
- A verified owner can work with their own consenting members. View mode alone never grants access to members of another trainer.
- Until the login chooses, `mode` is the account's own role, which is what the app shows today. An `OPERATOR` has to
  choose `ADMIN`.
- The choice is kept per login. If the permission ends, `mode` falls back to the account's own role.
- `mfa.required: true` and `verified: false`: show the challenge. `grants` lists working grants, verified or not.

| Status | code | When |
| --- | --- | --- |
| 403 | `MFA_REQUIRED` | `ADMIN` with an `OPERATOR` grant whose MFA is not verified. Run section 3, then retry |
| 403 | `MODE_NOT_ALLOWED` | Not in `availableModes` |
| 403 | `REAUTH_REQUIRED` | `PUT` with a login from before login sessions |

## 5. Backend: beans for other modules

```java
researchGuard.allowed(String userId)   // com.fitcore.api.domain.trainer.account.ResearchGuard
operatorGuard.allowed(String userId)   // com.fitcore.api.domain.trainer.account.OperatorGuard
```

True only if `userId` is the login of **this request**, holds a working grant of that type and passed MFA in this login
within 8 hours. Read from the DB on every call. Everything else is false: null, another user, a sandbox persona, a scheduled
job or a thread without the request's login. **The owner without a `RESEARCHER` grant is false too**; the owner can invite
their own email.

Call it in the service, with `securityUtils.getCurrentUserId()`, and answer 403 on false. Do not cache the result. Put such
routes outside `/api/admin/**` and `/api/v1/admin/**`, which `SecurityConfig` closes before the guard is asked.

## 6. Boundaries

- Every existing owner-only control stays owner-only: roles, trainer revocation, sandbox, delegation itself.
- The older `ADMIN` role delegation is unchanged. It has no MFA; moving those accounts to `OPERATOR` is a separate decision.
- A grant ends with revocation, suspension, any role change, withdrawal, or when its owner is no longer the owner.
- The sandbox and its 11 accounts are untouched. With the sandbox header or token all of section 2 to 4 answers
  403 `SANDBOX_ROUTE_BLOCKED`, and a persona can never hold a grant.

## 7. Wiring needed

1. **BFF:** forward `POST /auth/delegation/preview` (public) and the `/api/v1/**` paths above.
2. **Migration number:** V41 leaves V38 to V40 to the other modules. Flyway refuses a lower version after V41 is applied, so
   deploy those together with or before this one.
3. **`JWT_SECRET`:** authenticator secrets are encrypted with a key derived from it. Changing it means inviting delegates again.
4. **Not wired on purpose:** `OPERATOR` opens nothing until a module asks `operatorGuard`.
5. **Merging:** the existing files changed are `PrincipalDetails` and `TokenProvider` (the login's ID, also on refreshed
   tokens), `WithdrawnUserDataPurger` and `OwnerLinkStore` (the new tables). `SandboxResetCoverageTest` and
   `OwnerLinkFlowTest` list every table, so another module that adds one edits the same lists.
