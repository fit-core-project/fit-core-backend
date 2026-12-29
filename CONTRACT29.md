# Contract 29: email login, invited signup, email-social link

Branch `feature/fc29-auth`, base `bd3db53`, migration `V40`. Backend base path: `/api/v1/auth/email`.

- A new account, by email or by social login, needs an invitation code. Existing accounts sign in as before, without one.
- An email login ends in the **same** `POST /api/session/exchange` as a social login (`session-contract.md`). Cookies,
  refresh, logout and access JWTs do not change.
- An email login is one more linked login of the account, with the provider name `email`.

## 1. Rules for every call

- JSON in, JSON out, called like today's other APIs. No cookies.
- Calls marked **public** need no login. Do not send `Authorization` or `X-FitCore-Sandbox` on them.
- Errors are `{"status", "error", "code", "message"}`. Switch on `code`; `message` is Korean and can be shown.
- Never put a password, an email code, an invitation code, `ticket` or `loginCode` in a URL, log, error report or storage.
- Suggested FE pages: `/login`, `/signup`, `/password-reset`, `/my`. The backend links to none of them except
  `/oauth2/redirect` and `/my`, which exist today.

## 2. Endpoints

All paths are below `/api/v1/auth/email`.

| Call | Login | Body | Success |
| --- | --- | --- | --- |
| `POST /signup/start` | public | `{"email"}` | `202` challenge |
| `POST /signup/complete` | public | `{"challengeId", "code", "password", "invitationCode", "name"?}` | `201 {"loginCode"}` |
| `POST /login` | public | `{"email", "password"}` | `200 {"loginCode"}` |
| `POST /password/forgot` | public | `{"email"}` | `202` challenge |
| `POST /password/reset` | public | `{"challengeId", "code", "password"}` | `204` |
| `POST /social-signup/{provider}/start` | public | `{"invitationCode"}` | `200 {"ticket"}` |
| `POST /social-signup/open` | public | form field `ticket` | `303` to the provider |
| `GET /link` | yes | - | `200 {"email": "me@example.com"}`, or `{"email": null}` |
| `POST /link/start` | yes, last 5 min | `{"email"}` | `202` challenge |
| `POST /link/confirm` | yes, last 5 min | `{"challengeId", "code", "password"}` | `204` |
| `DELETE /link` | yes, last 5 min | - | `204` |

`{provider}` is `google`, `kakao` or `naver`. A challenge is:

```json
{"challengeId": "32 hex characters", "expiresIn": 600, "resendAfter": 60}
```

- `code` is the 8-character code in the email. Case, spaces and `-` do not matter. It works once, for 10 minutes, with its
  own `challengeId`, and for at most 10 tries.
- `password` is at least 10 characters and at most 72 UTF-8 bytes, and is not the email address or one repeated character.
- `name` is optional, up to 50 characters.
- `loginCode` is 43 base64url characters, good for one exchange within 2 minutes. Send it at once:
  `POST /api/session/exchange` with `Authorization: Bearer <loginCode>`, exactly like the code of `/oauth2/redirect#code=`.

## 3. Flows

**Email signup.** `signup/start`, then ask for the code, password and invitation code, then `signup/complete`, then exchange.
The user, the email login and the invitation claim are saved together or not at all. After `INVITATION_*`,
`PASSWORD_INVALID`, `AUTH_BUSY` or `503`, the same `challengeId` and `code` can be sent again.

**Already registered or unknown address.** `signup/start` and `password/forgot` always answer `202`, so the answer never says
whether an address has an account. Only the mailbox shows the difference:

| Address | Mail for `signup/start` | Mail for `password/forgot` |
| --- | --- | --- |
| Has an email login | Notice: already registered | Code |
| Has an account, but only social logins | Notice: already registered | Notice: already registered |
| Unknown | Code | None |

Say "check your mailbox", not "sent".

**Password recovery.** `password/forgot`, `password/reset`, then sign in. A reset ends every session that was opened with this
email login. Sessions opened with a linked social login stay.

**Social signup.** `social-signup/{provider}/start`, then submit a top-level HTML form (`method=post`,
`application/x-www-form-urlencoded`, one field `ticket`) to `social-signup/open`, like `owner-link/open`. The ticket works
once, for 10 minutes. The invitation code stays on the server. The result comes back to:

| Redirect | Meaning |
| --- | --- |
| `{FE}/oauth2/redirect#code=...` | Signed in, as today. If the social login already had an account, the invitation is **not** used |
| `{FE}/oauth2/redirect?error=INVITATION_REQUIRED` | No account yet and no valid invitation ticket. Also the result of a plain social login by a new person |
| `{FE}/oauth2/redirect?error=INVITATION_INVALID` | The invitation was refused. No account was made |
| `{FE}/oauth2/redirect?error=INVITATION_UNAVAILABLE` | Invitations are not working. No account was made |
| `{FE}/oauth2/redirect?error=EXPLICIT_LINK_REQUIRED` | The email belongs to an account. Sign in the usual way, then link |
| `{FE}/oauth2/redirect?error=SOCIAL_SIGNUP_FAILED` | Any other failure of a social signup |

**Social login of an existing person.** Unchanged: `/oauth2/authorization/{provider}`.

**Add an email login to a social account.** Needs a login from the last 5 minutes and the code from the new mailbox.
`link/start`, then `link/confirm`. It works as follows:

| The email address | Result |
| --- | --- |
| Has no email login | It is added to the current account |
| Is the only login of another account that has no records | It moves to the current account. The password becomes the new one, and sessions opened with the old one end |
| Belongs to an account with records, and the current account has none | `409 REVERSE_REQUIRED`: sign in by email, then link the social login |
| Both accounts are empty, and the email account is older | `409 REVERSE_REQUIRED`, as above |
| Both accounts have records | `409 LINK_CONFLICT`. Nothing changes |

Records never move between accounts. The login moves to the account that has the records, so nothing is merged, lost or
duplicated. Joining two accounts that both have records is not supported.

**Add a social login to an email account.** The existing `/api/v1/auth/owner-link/**`, unchanged. An email login counts as a
fresh login, and no invitation is needed.

## 4. Errors

| Status and code | Where | What to do |
| --- | --- | --- |
| `400 EMAIL_INVALID` | start, forgot, login, link/start | Fix the address |
| `400 PASSWORD_INVALID` | complete, reset, confirm | Fix the password; keep the code |
| `400 CODE_INVALID` | complete, reset, confirm | Wrong, expired, used, or 10 tries. Try again or request a new code |
| `400 C001` | any | Malformed JSON, a bad `name`, or an unknown `{provider}` |
| `401 EMAIL_LOGIN_FAILED` | login | Unknown address, wrong password or inactive account. Never told apart |
| `401`, empty body or `U003` | `link` calls | Not signed in, as for every other API |
| `403 INVITATION_REQUIRED` | complete, social start | Ask for the invitation code |
| `403 INVITATION_INVALID` | complete, social start | The invitation was refused. Social start only checks that the code could be one; the real check comes back as `?error=` |
| `403 REAUTH_REQUIRED` | link start, confirm, delete | Sign in again, then retry within 5 minutes |
| `403 UNLINK_FORBIDDEN` | link delete | Signed in with this email login now. Sign in with a social login first |
| `403 ACCOUNT_ACCESS_DENIED` | link calls | The account is not active |
| `403 SANDBOX_ROUTE_BLOCKED` | any | Called as a sandbox account. Leave the sandbox first |
| `403`, plain text, no `code` | any | The `Origin` is not in `CORS_ALLOWED_ORIGINS` |
| `403 TICKET_INVALID` | social open | Unknown, used or expired ticket, or a ticket in the URL. Start again |
| `409 EMAIL_ALREADY_REGISTERED` | complete | Sign in instead |
| `409 REVERSE_REQUIRED`, `409 LINK_CONFLICT` | link confirm | See the table above |
| `409 INVALID_STATE` | link start, confirm, delete | The account already has an email login, has changed, or has none to remove. Reload |
| `409 AUTH_BUSY` | complete, reset, link | Another request was in the way. Nothing changed; retry |
| `429 RATE_LIMITED` | any public call except social open, link start | Wait for the seconds in `Retry-After` |
| `503 EMAIL_UNAVAILABLE` | start, forgot, link start | Mail is not configured or is overloaded |
| `503 INVITATION_UNAVAILABLE` | signup start, complete, social start | The invitation module is missing |

**Limits.** Success and failure both count, for known and unknown addresses alike.

| What | Limit |
| --- | --- |
| Mail to one address, for each of signup, recovery and linking | 1 a minute, 5 an hour |
| Mail started by one client IP | 60 an hour |
| All mail of the server | 300 an hour by default |
| Login for one address from one client IP | 10 in 15 minutes. A right password resets it |
| Login for one address | 50 an hour |
| Login from one client IP | 200 in 15 minutes |
| `signup/complete`, `password/reset` and social start from one client IP | 120 an hour |

The client IP comes from `X-Forwarded-For`, as everywhere in this backend. A BFF or proxy must pass the browser's address, or
all visitors share one limit.

## 5. FE changes outside these calls

- `linkedProviders` in `GET /api/profile/me` may now contain `email`. In `GET /api/v1/auth/owner-link/providers` only
  `currentProvider` can be `email`; its `linkedProviders` lists social logins only. Accept both.
- `DELETE /api/v1/auth/owner-link/email` is refused; use `DELETE /api/v1/auth/email/link`.
- `/oauth2/redirect` must read `?error=`. Release this before or together with the backend.

## 6. Wiring

**Invitation module (required for any new account).** A Spring bean named exactly `signupInvitation` with:

```java
public void claim(String code, String userId)
```

- Called once per new account, by reflection, inside the signup transaction, after the user row is inserted.
- It must join that transaction (`REQUIRED` or `MANDATORY`, never `REQUIRES_NEW` or async). If anything later fails, the claim rolls
  back with the user.
- It must return `void`. Return normally to accept, and throw to refuse. A method that returns a value counts as missing, so
  that a `false` is never read as accepted.

| `claim` throws | Email signup | Social signup |
| --- | --- | --- |
| Any `RuntimeException`, including `DataIntegrityViolationException` | `403 INVITATION_INVALID` | `?error=INVITATION_INVALID` |
| `ConcurrencyFailureException` | `409 AUTH_BUSY` | `?error=SOCIAL_SIGNUP_FAILED` |
| Any other `DataAccessException`, or a `TransactionException` | `503 INVITATION_UNAVAILABLE` | `?error=INVITATION_UNAVAILABLE` |

- `code` is what the person typed, without surrounding spaces, 1 to 128 characters. Do not log it.
- If the bean or method is missing, every new signup is refused. Existing logins keep working.
- `userId` is the account made at signup. If that account later gives its only login to an older account, the claim still
  names the first `userId`.
- The configured owner Kakao login (`app.trainer.master.*`) can still create its account without an invitation, because
  after a data reset nobody else could invite the owner.

**Mail (required for email signup, recovery and linking).** Resend HTTP API, no new dependency:

| Environment variable | Value |
| --- | --- |
| `APP_MAIL_API_KEY` | API key. Empty means mail is off, and the calls answer `503 EMAIL_UNAVAILABLE` |
| `APP_MAIL_FROM` | Verified sender, for example `FitCore <no-reply@example.com>` |
| `APP_MAIL_GLOBAL_PER_HOUR` | Optional cap for all mail, default `300` |

**Existing settings used:** `app.frontend-url`, `CORS_ALLOWED_ORIGINS`, `JWT_SECRET`. Changing `JWT_SECRET` voids open email codes.
