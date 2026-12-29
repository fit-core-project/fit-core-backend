# One-time login proof: interface for the session worker

Branch `feature/auth-proof-1229`, base `edfcf0e`. Package `com.fitcore.api.global.auth.proof`. It does not touch
`TokenProvider`, `SecurityConfig`, `PrincipalDetails` or `global.auth.session`.

**Release this branch and the session branch together.** This branch alone gives the frontend no access JWT, and the
session branch alone still puts the JWT in the URL.

## What happens

1. OAuth success creates the login JWT with `tokenProvider.createToken(...)`, keeps it in memory under `SHA-256(code)`,
   and redirects to `{FE}/oauth2/redirect[?mode=<mode>]#code=<code>`. The code is 32 random bytes as 43 base64url
   characters. The JWT itself never leaves the server. The `ownerLink` redirects have not changed.
2. `POST /api/v1/auth/session/exchange` with `Authorization: Bearer <code>` reaches `LoginProofFilter`, which runs before
   the whole Spring Security chain. It checks the Origin, takes the code once, and passes on the request with
   `Authorization: Bearer <login JWT>`.
3. `JwtFilter` and `LoginSessionController.exchange` then work as they do now. `Authentication` is the social login, with
   its `loginId`, `socialAccountId`, `tokenEpoch` and `loginAt`.

The filter answers these itself, and the controller is not called:

| Answer | When | Is the code spent? |
| --- | --- | --- |
| `403 ORIGIN_NOT_ALLOWED` | Not exactly one `Origin`, or not the origin of `app.frontend-url` | No |
| `401 LOGIN_PROOF_INVALID` | Any JWT, or a code that is missing, wrong or 2 minutes old. Also any query string, any body, or a method other than POST | No |
| `409 LOGIN_PROOF_USED` | Same code again within its 2 minutes | Already spent |

## Required in the session branch

1. In `LoginSessionController.exchange`, before anything else:

   ```java
   if (!LoginProofFilter.isProven(request)) {
       throw LoginSessionException.proofInvalid();
   }
   ```

   This is a server-side request attribute, so no client can send it. It keeps the endpoint closed if the filter is ever
   removed, reordered or misses a path.
2. Keep the `login.getLoginId() == null` check in `LoginSessionService.exchange`. That `jti` is the signed proof-only
   marker: only `createToken` sets it, and those JWTs no longer leave the server. **`renew` must never set a `jti`**, and
   no response may contain a `createToken` JWT.
3. Keep `UNIQUE (login_id)` as the second one-time check.
4. Tests that send a `createToken` JWT to `/exchange` now get 401. Get a code first, with the injected `LoginProofStore`:

   ```java
   String code = loginProofs.issue(tokenProvider.createToken(authentication, null));
   // POST /api/v1/auth/session/exchange, Authorization: Bearer <code>, Origin: http://localhost:3000
   ```

`SecurityConfig` needs no change for this. `/exchange` must stay `authenticated()`; do not add it to `permitAll`.

## Limits

- The code is spent before the controller runs. After `SESSION_BUSY` or a `5xx` from `exchange`, the same code answers
  `409 LOGIN_PROOF_USED`. `session-contract.md` section 4 tells the frontend what to do then.
- One backend instance only. A restart between the redirect and the exchange means signing in again.
- At most 10,000 codes at a time. Beyond that the oldest is dropped.
- As with `?token=` before, the code is not tied to the browser that started the login.
