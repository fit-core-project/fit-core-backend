# Session contract: 30-day login

Base `e279d3e`, branch `feature/session-30d-1229`, 2026-12-29. Migration `V29`. No new environment variable.

- The access JWT stays a 1-hour Bearer token, used exactly as today. One from a session stops working **at once** when that
  session ends, for example at logout, even if its hour is not over.
- A refresh credential in an HttpOnly cookie gets new access JWTs until **30 days after the social login**. Refreshing
  never moves that end. After it, the person signs in again.
- **The social login redirect changes** to `{FE}/oauth2/redirect#code=<code>`, or `{FE}/oauth2/redirect?mode=<mode>#code=<code>`
  when there is a mode. The code is a one-time proof: 43 base64url characters, good for one `exchange` within 2 minutes.
- No URL carries an access JWT any more. The first one comes from `exchange`, and an access JWT cannot start a session.
- The `{FE}/my?ownerLink=verified` and `?ownerLink=failed` redirects are unchanged.

Release the frontend first, reading both `#code=` and the `?token=` of the old backend. A frontend that reads only `?token=`
cannot sign in to the new backend. Remove `?token=` afterwards.

## 1. Endpoints

The browser calls only the BFF. The BFF calls the backend. No request body, no query string.

| Browser -> BFF | BFF -> backend | Headers the BFF sends |
| --- | --- | --- |
| `POST /api/session/exchange` | `POST /api/v1/auth/session/exchange` | `Origin`, `Authorization: Bearer <code from the redirect>`, `Cookie` if there is one |
| `POST /api/session/refresh` | `POST /api/v1/auth/session/refresh` | `Origin`, `Cookie` |
| `POST /api/session/logout` | `POST /api/v1/auth/session/logout` | `Origin`, `Cookie` |

The backend refuses an `exchange` that has a query string or a body, or a JWT in place of the code.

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
| `exchange` | `409` `LOGIN_PROOF_USED` | This code was already exchanged (double effect, reload) | Go on. Keep the cookie |
| `exchange` | `401` `LOGIN_PROOF_INVALID`, or `U003` for an inactive account | The code is missing, wrong or older than 2 minutes, a JWT was sent instead, or the account is inactive | No session. Call `logout`, then sign in |
| `exchange` | `409` `SESSION_BUSY`, `5xx`, network failure | The code may be spent and there may be no session | **Do not send the code again.** Keep the cookie and start a new social login |
| `refresh` | `401` `SESSION_INVALID` | Ended, revoked, reused, or the account changed | Signed out. Show the login |
| `refresh`, `logout` | `409` `SESSION_BUSY`, `5xx`, network failure | Nothing is decided | Retry with the same cookie. **Not a logout** |

Without a login, every session endpoint still answers in this format, never with an empty body or a login page:

| Anonymous call | Answer |
| --- | --- |
| `exchange` without `Authorization`, or with anything that is not a code | `401` `LOGIN_PROOF_INVALID` |
| `refresh` without the cookie, or with an unknown one | `401` `SESSION_INVALID` |
| `logout` without the cookie, or with an unknown one | `204`, and the cookie is deleted |
| Any other `/api/**` call without a JWT, or with an expired or malformed one | `401` with an **empty body**, as today |
| Any call with a correctly signed JWT whose login has ended | `401` `U003` |

So check the status before parsing the body of an API error. The last row also applies to `refresh` and `logout`: a dead JWT in
`Authorization` is refused before the cookie is read, which is why section 6 says not to send one.

Only `logout` deletes the cookie. Do not delete it on a `refresh` 401: another tab may have just signed in. A dead cookie
is harmless, and the next login overwrites it.

## 5. Tabs and retries

- `refresh` replaces the credential. For 60 seconds the old one still works and returns **the same** new one, so parallel
  tabs, late responses and immediate retries all end with the same cookie. No cross-tab lock is needed.
- After those 60 seconds an old credential counts as stolen, and the whole session ends. So retry a failed `refresh` at
  once, not minutes later.
- Refresh when the access JWT is missing or about to expire, and once after a `401` from the API. One call per tab at a time.

## 6. Rules for the frontend

- Call `exchange` once, right after `/oauth2/redirect` receives the code. Read it from `location.hash` in the browser (it is
  never sent to a server), and remove it from the address bar first (`history.replaceState`), before analytics or error
  reporting can read the URL. Use the returned `accessToken` from then on.
- Treat the code like a password until it is exchanged: not in a query string, a log, an error report or browser storage.
- Do not send `Authorization` or `X-FitCore-Sandbox` on `refresh` and `logout`, nor `X-FitCore-Sandbox` on `exchange`.
- If the `uid` claim after a `refresh` differs from the one in use, another tab signed in as someone else. Drop all client
  state and reload.
- Linking a social login still needs a real login from the last 5 minutes. A refresh does not count: `REAUTH_REQUIRED`
  means a new social login, followed by `exchange`.
- After `logout`, drop the access JWT in every tab. The backend refuses it from then on with `401` `U003`, in every tab and for
  every JWT of that login. Other logins of the same person, for example on another device, go on.

## 7. What ends a session

Checked against the database on every refresh: logout, 30 days, reuse of an old credential, a new login in the same browser,
withdrawal, suspension (also after a later restore), a role change, and unlinking or moving the social login that was used.
The new JWT carries the login's original permission epoch, so a refresh never gives more than that login had. Roles are read
on every request.

Every API request with a session's JWT makes the same checks, so all of these take effect on the next request, not after the
hour. The JWT names its session in the `ls` claim by the login's id, never by anything from the refresh cookie.

Logins made before this release have no session. They work until their JWT expires, as today.
