# Session contract: 30-day login

Base `e279d3e`, branch `feature/session-30d-1229`, 2026-12-29. Migration `V29`. No new environment variable.

- The access JWT stays a 1-hour Bearer token, used exactly as today.
- A refresh credential in an HttpOnly cookie gets new access JWTs until **30 days after the social login**. Refreshing
  never moves that end. After it, the person signs in again.
- The social login redirect is unchanged: `{FE}/oauth2/redirect?token=<access JWT>`. That JWT is the one-time proof.

## 1. Endpoints

The browser calls only the BFF. The BFF calls the backend. No request body, no query string.

| Browser -> BFF | BFF -> backend | Headers the BFF sends |
| --- | --- | --- |
| `POST /api/session/exchange` | `POST /api/v1/auth/session/exchange` | `Origin`, `Authorization: Bearer <JWT from the redirect>`, `Cookie` if there is one |
| `POST /api/session/refresh` | `POST /api/v1/auth/session/refresh` | `Origin`, `Cookie` |
| `POST /api/session/logout` | `POST /api/v1/auth/session/logout` | `Origin`, `Cookie` |

`exchange` and `refresh` answer `200`:

```json
{"accessToken": "eyJ...", "expiresIn": 3600, "sessionExpiresAt": "2027-01-28T03:00:00Z"}
```

- Both always send one `Set-Cookie` with the refresh credential. It is never in the JSON, so the BFF can pass the body on.
- `expiresIn` is in seconds. It is below 3600 only in the last hour of the 30 days.
- `logout` answers `204` and a `Set-Cookie` that deletes the cookie, even when there was no valid session.

## 2. Cookie

```
Set-Cookie: __Host-fitcore_session=<opaque>; Path=/; Max-Age=<seconds left>; Secure; HttpOnly; SameSite=Lax
```

- The backend writes it, without `Domain`. **The BFF relays `Set-Cookie` as it is**, so it belongs to the FE origin.
- To the backend, the BFF sends only this cookie, as `Cookie: __Host-fitcore_session=<value>`.
- Never put the value in JSON, a URL, a log, an error report or `localStorage`.

## 3. Origin (CSRF)

- The BFF compares the browser's `Origin` with its own configured FE origin before doing anything, and answers 403 when
  it is missing or different. Do not derive the trusted origin from `Host` or `X-Forwarded-Host`.
- The BFF then forwards the browser's real `Origin`. Do not hard-code it.
- The backend checks it again: exactly one `Origin`, equal to the origin of `app.frontend-url`. That is the setting the
  login redirect already uses. The same origin must be in `CORS_ALLOWED_ORIGINS`, as for today's API calls.

## 4. Errors

JSON errors are `{"status", "error", "code", "message"}`.

| Call | Status and code | Meaning | What to do |
| --- | --- | --- | --- |
| any | `403` `ORIGIN_NOT_ALLOWED`, or a plain-text 403 from the CORS filter | Wrong origin | Configuration error. Keep the cookie |
| `exchange` | `409` `LOGIN_PROOF_USED` | This login was already exchanged (double effect, reload, retry) | Go on. Keep the cookie |
| `exchange` | `401`, any code or an empty body | Not a login from the last 5 minutes, or an inactive account | No session. Call `logout`, then sign in |
| `refresh` | `401` `SESSION_INVALID` | Ended, revoked, reused, or the account changed | Signed out. Show the login |
| any | `409` `SESSION_BUSY`, `5xx`, network failure | Nothing is decided | Retry with the same cookie. **Not a logout** |

Only `logout` deletes the cookie. Do not delete it on a `refresh` 401: another tab may have just signed in. A dead cookie
is harmless, and the next login overwrites it.

## 5. Tabs and retries

- `refresh` replaces the credential. For 60 seconds the old one still works and returns **the same** new one, so parallel
  tabs, late responses and immediate retries all end with the same cookie. No cross-tab lock is needed.
- After those 60 seconds an old credential counts as stolen, and the whole session ends. So retry a failed `refresh` at
  once, not minutes later.
- Refresh when the access JWT is missing or about to expire, and once after a `401` from the API. One call per tab at a time.

## 6. Rules for the frontend

- Call `exchange` once, right after `/oauth2/redirect` receives the token, and remove the token from the address bar first
  (`history.replaceState`). Use the returned `accessToken` from then on.
- Do not send `Authorization` or `X-FitCore-Sandbox` on `refresh` and `logout`, nor `X-FitCore-Sandbox` on `exchange`.
- If the `uid` claim after a `refresh` differs from the one in use, another tab signed in as someone else. Drop all client
  state and reload.
- Linking a social login still needs a real login from the last 5 minutes. A refresh does not count: `REAUTH_REQUIRED`
  means a new social login, followed by `exchange`.
- After `logout`, drop the access JWT in every tab. One that was already issued stays valid until it expires, up to 1 hour.

## 7. What ends a session

Checked against the database on every refresh: logout, 30 days, reuse of an old credential, withdrawal, suspension (also
after a later restore), a role change, and unlinking or moving the social login that was used. The new JWT carries the
login's original permission epoch, so a refresh never gives more than that login had. Roles are read on every request.

Logins made before this release have no session. They work until their JWT expires, as today.
