# Sandbox account switching: backend contract

Base `a426a11`, 2026-12-29. No migration, no new setting. The header panel of `contract.md` is unchanged and works beside this.

The owner can switch the whole app to one synthetic persona. The persona gets its own short access token, used **without**
`X-FitCore-Sandbox`. Going back is throwing that token away and using the owner's token again.

## 1. Enter

`POST /api/v1/admin/sandbox/enter` with the owner's ordinary access token and `{"persona": "TRAINER"}` (or `MEMBER_1` to `MEMBER_10`):

```json
{"accessToken": "eyJ...", "persona": "TRAINER", "userId": "385c8561-...", "expiresAt": "2026-12-29T07:41:00Z"}
```

- `userId` is the synthetic account, the same as the token's `uid` claim. Nothing about the owner is in the answer.
- `expiresAt` is exactly the token's `exp`: **15 minutes, or when the owner's access token expires if that is sooner.**
- There is no refresh and no cookie. To go on, enter again with the owner's token.
- It never creates the sandbox. Call `POST /api/v1/admin/sandbox` first (repeating it is harmless).

| Status | code | When |
| --- | --- | --- |
| 400 | `C001` | `persona` is missing or not exactly one of the eleven keys |
| 401 | any | No valid owner login, whatever the code. Refresh the owner's token and retry, or sign in again |
| 403 | | Not the verified owner, including delegated admins |
| 403 | `SANDBOX_ROUTE_BLOCKED` | Called with a persona's token |
| 409 | `SANDBOX_NOT_READY` | This account does not exist yet. A sandbox made with two members gets the rest from the `POST` above (`contract.md` section 9) |

## 2. Use

Send `Authorization: Bearer <accessToken>` and no sandbox header. A successful answer carries `X-FitCore-Sandbox: <persona>`.

Open: every route the header opens (`contract.md` section 3, plus `/api/weight/**`), and `GET /api/v1/ai/readiness`.
Quotas, budget and data are those of the same persona under the header.

| Status | code | When | What to do |
| --- | --- | --- | --- |
| 401 | `SANDBOX_TOKEN_INVALID` | Expired, owner signed out or no longer the owner, sandbox reset, persona gone | Drop this token, go back to the owner. **Not a sign-out of the owner** |
| 401 | empty body | Not a token of this server | Same |
| 403 | `SANDBOX_HEADER_MIXED` | The token and `X-FitCore-Sandbox` together, whatever its value | Send only one |
| 403 | `SANDBOX_ROUTE_BLOCKED` | Sandbox controls, administration, `/api/v1/auth/**`, withdrawal, any route not listed, `/api/health` | Use the owner's token |

An ended token answers 401 on every route, public ones included.

## 3. What is checked on every request

The signature and time; the owner's login by the same rules as the owner's own token (account, permission epoch, linked
social login, live session); that this login is the master owner now; that the persona is still that owner's, the same
account, active and not reset since. Nothing is stored for a token, so there is nothing to clean up.

- Refreshing the owner's login keeps the token. Logout, a reused refresh credential, a new login in the same browser,
  suspension, a role change or unlinking ends it on the next request. So does a reset, for all personas.
  Adding the missing members to an earlier sandbox ends no token.
- The token is signed with a key derived from `JWT_SECRET`, not with the key itself. Neither kind of token is accepted as
  the other.
- Readable claims: `sub` and `uid` (the persona), `aep`, `sandbox`, `iat`, `exp`. `ref` is the encrypted reference to the
  owner's login. There is no email, `auth`, `profileImage`, `sid`, `ls` or `jti`.

## 4. Please check: possible contract concerns

1. **Short tokens.** With 2 minutes left on the owner's token, the persona gets 2 minutes. If less than 15 minutes are left,
   refresh the owner first, then enter.
2. **A 401 now exists inside the sandbox.** `contract.md` promised that only 401 means signed out. A client that refreshes or
   signs out on any 401 must first look at which token it sent.
3. **`refresh` and `logout` with a persona's token are refused** (403) before the cookie is read. Send them without
   `Authorization`, as `session-contract.md` already says.
4. **Sign-up agreements are closed to a persona.** Skip `/api/v1/auth/agreements` while switched, or the app may stop at that screen.
5. **A BFF that verifies JWT signatures with `JWT_SECRET` cannot verify this one.** Reading the claims works. `sub` is an ID, not an email.
6. **`exchange` answers 401 `LOGIN_PROOF_INVALID`** (or 403 for a wrong origin) to a persona's token, not `SANDBOX_ROUTE_BLOCKED`:
   the login code check runs before any token is read. Likewise `/oauth2/**` is a page navigation that ignores tokens.
7. **On `/enter` itself the old header is ignored**, as on the other controls. It is refused only together with a persona's token.
8. **`GET /api/v1/ai/readiness` is open to the token but still closed to the header**, so the header panel is exactly as before.
