# Owner role sandbox: backend contract

Status: **IMPLEMENTED** on `feature/owner-sandbox-1229`. Written before the code; section 8 records what changed while
building. No path, header, field or error code in the plan changed.

The owner can use the app as one synthetic trainer or one of ten synthetic members, without signing out and
without becoming any real person. Nobody else can see or use it. The first release had two members; section 9 is the
upgrade and what it means for the frontend.

## 1. How it works

- The owner keeps their own login and JWT. The other way in, a short token for one persona without this header, is in
  `sandbox-enter-contract.md`.
- One request header selects who a single request acts as. **No header = the real owner.** Leaving the sandbox is
  therefore just "stop sending the header". There is nothing to undo on the server and it cannot fail.
- The eleven accounts are ordinary rows with a permanent sandbox marker. They have no social login.
- The eleven accounts can connect only to each other. Codes from outside are unknown inside, and the reverse.

| Persona key | Role | Starting state |
| --- | --- | --- |
| `TRAINER` | TRAINER | capacity 10, all ten members approved and connected |
| `MEMBER_1` ... `MEMBER_10` | MEMBER | SERVICE consent given, connected to `TRAINER` |

SENSITIVE consent, trainer sharing consent and shares are **not** pre-given, so those screens can be tried for real.

## 2. Control endpoints

Always send `Authorization: Bearer <owner token>`. The sandbox header is ignored here: these always run as the owner.

| Method and path | Body | Success |
| --- | --- | --- |
| `GET /api/v1/admin/sandbox` | none | `200` state |
| `POST /api/v1/admin/sandbox` | none | `200` state. Creates the accounts that are missing (section 9). Repeating it changes nothing. |
| `POST /api/v1/admin/sandbox/reset` | `{"confirmed": true}` | `200` state. Back to the starting state above. |

State:

```json
{
  "ready": true,
  "personas": [
    {"key": "TRAINER",  "role": "TRAINER", "nickname": "샌드박스 트레이너"},
    {"key": "MEMBER_1", "role": "MEMBER",  "nickname": "샌드박스 회원 1"},
    {"key": "MEMBER_2", "role": "MEMBER",  "nickname": "샌드박스 회원 2"},
    ... MEMBER_3 to MEMBER_9 ...
    {"key": "MEMBER_10", "role": "MEMBER", "nickname": "샌드박스 회원 10"}
  ]
}
```

`ready` is true only when all eleven accounts exist, and `personas` lists the ones that exist now. Before the first
`POST` that is `{"ready": false, "personas": []}`. Whenever `ready` is false, offer the `POST`. `GET` never creates
anything. The order is always TRAINER, MEMBER_1, MEMBER_2, ... MEMBER_10 (by number, not by text).
`nickname` is the current one, so it changes if a persona edits its profile.

With the header there is no switch or exit endpoint. Switching is a different header value and exiting is no header.

## 3. The request header

```
X-FitCore-Sandbox: TRAINER | MEMBER_1 | MEMBER_2 | ... | MEMBER_10
```

- Exact upper-case key, exactly once. It is never an account ID.
- When it was applied, the response carries the same header with the same value. **If a successful (2xx) response to a
  request that sent the header does not echo it, the sandbox was not applied** (for example an older backend) and the
  request ran as the real owner. Stop and leave the sandbox.
- Refusals from section 4 (`SANDBOX_*` and 401) and the control endpoints never carry the echo. Handle those by status
  and `code`. A missing echo there is normal and is not a reason to leave.
- A signed-in request with this header either acts as that persona or fails. It never falls back to the owner.
- CORS: the header is allowed on requests and exposed on responses.

Works with the header (everything else is refused):

- `GET|PUT /api/profile/me`, `GET /api/profile/check-nickname/{nickname}`, `GET /api/users/**`
- `/api/diet-logs/**`, `/api/nutrition-targets/**`, `/api/programs/**`, `/api/routines/**`, `/api/workouts/**`
- `GET /api/exercises/**`
- `/api/ai/**`
- `/api/trainer/**`, `GET|DELETE /api/trainer-applications/me`

Refused with the header: `DELETE /api/profile/me` (withdrawal), `/api/admin/**`, `/api/dev/**`, `/api/v1/auth/**`
(social linking, sign-up agreements) and every other path not listed above, so a new API stays closed until it is
listed. Ask for sign-up agreements as the owner, without the header. The public login start (`/oauth2/**`) is a page
navigation, not an API call, and never reads the header.

With the header, `GET /api/trainer/me` returns the persona's role and `owner: false`. Decide whether to show sandbox
controls from the owner's own answer (no header), not from this one.

## 4. Errors

Same body as other errors: `{"status", "error", "code", "message"}`. None of these is a sign-out; only 401 is.

| Status | code | When |
| --- | --- | --- |
| 403 | `SANDBOX_OWNER_ONLY` | Header sent by anyone who is not the verified owner, including delegated admins |
| 403 | `SANDBOX_ROUTE_BLOCKED` | The path or method is not available inside the sandbox |
| 400 | `SANDBOX_HEADER_INVALID` | Blank, repeated, wrong case or unknown value |
| 409 | `SANDBOX_NOT_READY` | This account is not created yet: call `POST /api/v1/admin/sandbox`. Also returned by reset while any account is missing. |
| 409 | `SANDBOX_INCOMPLETE` | Only from that `POST`: some accounts exist, but not in a combination this server ever made. Nothing changed, and retrying does not help. |
| 409 | `SANDBOX_BUSY` | Create or reset collided with another request. Nothing changed; retry. |
| 400 | `C001` | Reset without `{"confirmed": true}` |
| 401 | | Not signed in, as everywhere else |
| 403 | | Control endpoints called by anyone who is not the owner |

## 5. AI usage and money

Changed by `hotfix-contract.md` (2026-12-29). AI calls made as a persona are real calls:

- Each persona has the standard daily counts, per-feature counts and per-minute limit of one person, separate from the
  other personas and from the real owner. Switching, leaving and resetting never give any count back.
- The global limits and the monetary budget are the same single ones as before, whoever calls.
- `GET /api/trainer/ai-budget/me` with the header returns **that persona's** usage with `quotaScope: "SANDBOX"`.
- Errors are unchanged: 429 `AI_RATE_LIMIT`, 503 `AI_PAID_UNAVAILABLE`.

## 6. Reset

Deletes only what belongs to the eleven synthetic accounts: records, routines, programs, profile edits, connections,
codes, shares, consents, coaching, PT schedule and sessions, challenge entries. Then it restores the starting state.

A request that was already running as a persona can still finish and save its result just after the reset. Wait for open
persona requests before resetting; resetting again also clears it.

It never deletes an account, so the accounts stay the same ones. It never touches AI counts, the budget ledger,
dispatch records, admin audit logs, the owner's own data or any other person's data.

## 7. What the frontend needs to do

1. Show the entry only when `GET /api/trainer/me` (no header) returns `owner: true`.
2. Call `GET /api/v1/admin/sandbox`. If it is 404 or 403, hide the feature and never send the header.
3. Keep the chosen persona per tab (memory or `sessionStorage`), not in shared storage.
4. Clear all cached user data whenever the persona changes, on exit and after a reset. IDs belong to one persona.
5. Always show a visible "sandbox" banner with an exit button while the header is being sent.
6. Trainer features still need their existing server flags. With `fit.trainer.enabled` off, trainer screens answer 404
   in the sandbox too.
7. The challenge ranking needs three members. Join it as at least three of the ten to see it.

## 8. What changed while building

- Section 3: the echo rule is corrected. The plan said any response without the echo means "leave the sandbox". That holds
  only for successful responses, because a refusal such as `SANDBOX_ROUTE_BLOCKED` has no echo either.
- Section 3: the blocked list is worded more exactly, and the `/oauth2/**` note is new. Behaviour is as planned.
- Section 6: the note about requests still running during a reset is new.
- A persona cannot take a nickname that a real account uses (409 `U006`, as for everyone). A persona's nickname never
  blocks a real account.
- Applying with the synthetic trainer's code while already connected returns the existing connection (200), as it does
  for real members. To try the approval flow, disconnect first, then issue a code and apply.
- If the owner withdraws, the ordinary retention job removes the synthetic accounts after the owner's own data.

## 9. From two members to ten

No path, field or existing code changed. There are eight more keys and one new 409 code. `V36` only widens the CHECK on
the persona key: it changes no row and creates no account.

A sandbox of the first release (exactly `TRAINER`, `MEMBER_1`, `MEMBER_2`) after deployment:

- `GET` answers `ready: false` with those three in `personas`. They can still be used, by header and by token. The other
  keys and reset answer `SANDBOX_NOT_READY`.
- One `POST` adds `MEMBER_3` to `MEMBER_10`, connected and with SERVICE consent, and `ready` becomes true. The three keep
  their IDs, records, profile edits, connections, codes, shares, tokens and AI usage. It is not a reset: a member who had
  left the trainer stays disconnected. The new eight start with unused AI counts of their own.
- It is all or nothing, under the same owner lock as create and reset. `SANDBOX_BUSY` means retry.
- Refused with `SANDBOX_INCOMPLETE`, changing nothing: any other partial set, a suspended or withdrawn synthetic account,
  or a synthetic trainer whose capacity is not 10.

For the frontend:

1. Do not read `ready: false` as "empty". Show the create button whenever it is false, also when `personas` has entries.
2. Take the list of personas from `personas` instead of a fixed three.
3. With all ten connected the trainer is full (`remaining: 0`). To try approval, disconnect one member first, as before.

Rolling back: the previous version cannot read the new keys. After an upgrade its sandbox `GET`, `POST` and reset fail;
the three original accounts and every real account keep working.
