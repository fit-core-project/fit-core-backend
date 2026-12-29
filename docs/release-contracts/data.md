# CONTRACT29 - research data (V42)

Base path: `/api/v1/research`. Every endpoint needs a login (`Authorization: Bearer ...`). There are no public paths.
Every response is `Cache-Control: no-store`. Instants are UTC ISO-8601 strings. Dates are `YYYY-MM-DD` in KST.

There are two separate audiences:

| Audience | Endpoints | Gate |
|---|---|---|
| Member (own consent) | `/consents`, `/consents/{purpose}` | Login only. Never depends on `researchGuard`, so withdrawing always works. |
| Analyst (aggregates) | `/reports`, `/reports/export`, `/dictionary` | `researchGuard.allowed(userId)`. The owner and admins get no bypass. |

`purpose` is one of `TRAINING`, `NUTRITION`, `RECOMMENDATION`. Each purpose is optional and independent of the others, of
the trainer consents (V17), of weight analytics (V32) and of the signup agreements (V27).

## 1. Member consent

### GET `/api/v1/research/consents` -> 200 `ConsentOverview`

```json
{
  "consents": [
    {
      "purpose": "TRAINING",
      "granted": true,
      "available": true,
      "reconsentRequired": false,
      "version": "2026-12-29.1",
      "grantedAt": "2026-12-29T03:00:00Z",
      "countedFrom": "2027-01-04",
      "notice": {
        "title": "...", "purpose": "...", "items": "...", "recipient": "...",
        "retention": "...", "refusal": "...", "withdrawal": "..."
      }
    }
  ],
  "history": [
    {
      "purpose": "TRAINING", "version": "2026-12-29.1", "grantedAt": "2026-12-29T03:00:00Z",
      "countedFrom": "2027-01-04", "endedAt": null, "endReason": null
    }
  ]
}
```

- `consents` always has all three purposes in the order above. No record means `granted: false`.
- `granted`: the consent is in effect right now.
- `available`: this account may opt in now. `false` for trainers, admins and sandbox accounts. Hide or disable the opt-in.
- `reconsentRequired`: an earlier opt-in lost its effect because the notice or the account state changed. Ask again.
- `version`: the current notice version. Send it back unchanged when opting in.
- `grantedAt`, `countedFrom`: `null` unless an opt-in is stored that has not been withdrawn.
- `countedFrom`: the first day whose records can be counted. It is always the Monday after the opt-in.
- `notice`: show these texts as they are. Do not write replacement texts in the FE.
- `history`: newest first, at most 50. `endReason` is `USER` (withdrawn), `LAPSED` (replaced by a new opt-in after
  `reconsentRequired`) or `null` while it has not been ended. A suspension or role change does not write an end here: the
  opt-in just stops being `granted` and never becomes valid again.

### PUT `/api/v1/research/consents/{purpose}` -> 200 `ConsentOverview`

Body: `{"version": "2026-12-29.1", "confirmed": true}`. The checkbox must start unchecked.
Repeating it while `granted` is true changes nothing.

| Status | `code` | When |
|---|---|---|
| 400 | `C001` | Unknown purpose, missing `version`, `confirmed` not `true`, malformed body |
| 401 | (may have no body) | Not logged in |
| 403 | `HTTP_403` | Trainer, admin or owner account, or any account that is not an active member |
| 409 | `HTTP_409` | `version` is not the current one. Reload the overview and show the new notice. |
| 429 | `HTTP_429` | More than 20 new opt-ins in 24 hours |

### DELETE `/api/v1/research/consents/{purpose}` -> 200 `ConsentOverview`

No body. It works for every logged-in real account, whatever its role, and is idempotent. Errors: 400 `C001`, 401.

### Rules the FE can state

- Not retroactive: only records that are both dated and entered on or after `countedFrom` are counted. Older records,
  including ones entered later with an old date, are never used.
- Withdrawal is immediate: once DELETE returns, no new report includes that member. Opting in again starts over with a new
  `countedFrom`, and records from before it are not picked up again.
- Reports made before the withdrawal stay. They hold only group averages and cannot be traced to a member. The notice says so.

## 2. Analyst endpoints

All three return 403 `HTTP_403` when `researchGuard` is absent, throws, has the wrong signature or returns `false`.
The guard is called before the data is read and again just before the response is returned, so a grant revoked in between
gives 403 and no data.

Reports are weekly snapshots (Monday to Sunday, KST). A scheduled job creates each one once, after the week has ended, and
never recalculates it. There is no endpoint to trigger one and no custom date range: comparing two overlapping reports
could expose one member.

### GET `/api/v1/research/reports?purpose=TRAINING` -> 200

`purpose` is optional (all purposes when omitted). Newest week first.

```json
{
  "minContributors": 10,
  "reports": [
    {
      "purpose": "TRAINING",
      "weekStart": "2027-01-04",
      "weekEnd": "2027-01-10",
      "noticeVersion": "2026-12-29.1",
      "dictionaryVersion": "2026-12-29.1",
      "metrics": [
        {"metric": "workout_days", "unit": "days", "suppressed": false, "contributors": 10, "mean": 3.5},
        {"metric": "working_sets", "unit": "sets", "suppressed": true, "contributors": null, "mean": null}
      ]
    }
  ]
}
```

- `contributors` is rounded down to a multiple of 5. Show it as "10 or more", not as an exact number.
- `suppressed: true` means it cannot be shown safely. The reason is deliberately not given. Do not show it as 0.
- There are no individual records, identifiers, exercise or food names, free text or breakdowns by personal attributes.

### GET `/api/v1/research/reports/export?purpose=TRAINING` -> 200 `text/csv;charset=UTF-8`

The same stored rows as `/reports`, one per week and metric. Header:

```
purpose,week_start,week_end,metric,unit,suppressed,contributors,mean,notice_version,dictionary_version
```

Suppressed rows have empty `contributors` and `mean`. It needs the bearer token, so fetch it as a blob rather than with a plain
link. `Content-Disposition` is sent but is not in the CORS exposed headers, so the FE should choose the file name itself.

### GET `/api/v1/research/dictionary` -> 200

```json
{
  "version": "2026-12-29.1",
  "minContributors": 10,
  "contributorRounding": 5,
  "usage": "...",
  "limitations": ["..."],
  "fields": [{"name": "week_start", "type": "date", "description": "..."}],
  "metrics": [
    {"metric": "workout_days", "purpose": "TRAINING", "unit": "days", "min": 0, "max": 7, "roundingStep": 0.5,
     "description": "..."}
  ]
}
```

Errors for all three: 401, 403 `HTTP_403`. `/reports` and `/reports/export` also give 400 `C001` for an unknown `purpose`.
Errors are JSON even for the export, so do not send `Accept: text/csv` alone.
The same content for people is in `docs/research-data-dictionary.md`.

## 3. Error body

```json
{"timestamp": null, "status": 409, "error": "HTTP_ERROR", "code": "HTTP_409", "message": "..."}
```

A 401 without a valid token may have an empty body. A request with the sandbox header `X-FitCore-Sandbox` is refused by the
existing sandbox filter with its own code before it reaches this module.

## 4. Wiring needed from other modules

1. **Guard (the only hard dependency).** The access/MFA module must register a Spring bean named exactly `researchGuard`
   with `public boolean allowed(String userId)`. It must check the live research grant and MFA on every call, without caching.
   It is called **twice per request**, before and after the read, so it must have no side effects and must not use up a
   one-time MFA proof. A guard that does would turn every request into a 403.
   It is called on the request thread, outside any transaction of this module. This module looks it up by name for every
   check and never compiles against it. Until it exists, the analyst endpoints answer 403 and consent works normally.
2. **SecurityConfig.** Nothing to change. `/api/v1/research/**` already falls under `anyRequest().authenticated()`.
3. **Migration order.** This module adds only `V42__research_data.sql`. V38-V41 belong to other workers and are absent here.
   They must be applied before or together with V42. Flyway rejects lower versions that arrive later.
4. **Account changes.** Nothing to call. Every suspension, restore or role change must keep raising
   `user_profiles.access_epoch`, as `AccountAccessStore.change` does today. That is what ends a research opt-in for good.
   Deleting the `user_profiles` row removes the opt-ins through the foreign key.

No production file outside `domain/research` is changed. One shared test file is touched, additions only (possible merge
conflict): `SandboxResetCoverageTest.KEPT` now lists `research_consents` and `research_reports`. A sandbox account cannot
opt in, so a sandbox reset has nothing to delete in either table.
