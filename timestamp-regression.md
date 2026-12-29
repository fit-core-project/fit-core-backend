# `user_profiles.updated_at` moved when an account was only read

Base `574e39e`, fix `c987113`, 2026-12-29. All data is synthetic.

## Result

- Reproduced on H2 and on MariaDB 10.11.16, **inside and outside the sandbox**. The sandbox is not the cause.
- Cause: `Doms` and `BodyComposition` had no `equals`. Hibernate therefore saw every loaded account that has either of them as edited, and wrote the row back whenever the transaction was writable.
- Fix: `@EqualsAndHashCode` on those two classes. No service, transaction, entity mapping or schema changed.
- The effect was more than a wrong time. The write sets every column, so an account read could undo an edit committed in the meantime. This is reproduced below and also fixed.

## The hypothesis, part by part

One JSON column was filled at a time, through the real API, before the fix:

| Column | Element type | Value equality before | Rewritten by a read |
|---|---|---|---|
| `doms` | `Doms` | no | **yes** |
| `body_composition_snapshot` | `BodyComposition` | no | **yes** |
| `pain_areas` | `PainAreas` | yes, `@Data` | no |
| `strength_baseline` | `StrengthBaseline` | yes, `@Data` | no |
| the four string lists | `String` | yes | no |
| none filled | | | no |

So the hypothesis is right for `Doms` and `BodyComposition` and wrong for `PainAreas`, which was left alone.

A manual workout record is what fills `doms`, which is why only accounts with such records were affected.

## Mechanism

1. Hibernate 7.2.12 keeps a snapshot of a JSON column by writing it to JSON and reading it back (`FormatMapperBasedJavaType.deepCopy`), so the snapshot always holds different objects.
2. At flush it compares the two with `Objects.deepEquals`, which for a list ends in the `equals` of each element. Without one, that is object identity, and never true.
3. `UserService` is `@Transactional` and not read-only, so `GET /api/profile/me` flushes. The auditing listener then sets `updated_at`, the only column that differed.

Reads in `readOnly` transactions do not flush, and did not rewrite anything.

## Before the fix

Each request ran from a stamp set to `2026-01-01 00:00:00`, because the column has whole seconds. H2 and MariaDB gave the same lines. "Updates" is Hibernate's own count of account UPDATEs.

| Request | `updated_at` moved for | Updates |
|---|---|---|
| `GET /api/profile/me` | real member, sandbox `MEMBER_1`, owner | 2 |
| `GET /api/users/condition` | real member, `MEMBER_1` | 1 |
| `GET /api/users/preferences` | real member, `MEMBER_1` | 1 |
| `PUT /api/trainer/privacy/consents/SENSITIVE` | real member, `MEMBER_1` | 1 |
| `POST /api/workouts`, same muscle again the same day | real member, `MEMBER_1` | 1 |

The owner's row was only measured with `doms` filled.

Not affected: `GET /api/workouts/recent`, `/attendance`, `/api/trainer/privacy/consents`, `/api/trainer/links`, `POST /api/diet-logs`, and a workout dated five days ago.

In the reported journey (owner and member have manual records, then the sandbox is used and reset) no sandbox request touched a real account. The owner's and the member's own `GET /api/profile/me` did.

```
GET /api/profile/me: owner [updated_at], Hibernate account updates 2
GET /api/profile/me: member [updated_at], Hibernate account updates 2
```

Lost edit, with `notes` changed and committed while another transaction had only read the account:

```
expected: "edited while reading DOMS"
 but was: "null"
```

## Before and after

`AccountStampTest` (H2) and `AccountStampMariaTest` (MariaDB) run the same 17 cases: real Spring Security filter chain, signed logins, MockMvc, committed rows.

| | H2 | MariaDB |
|---|---|---|
| Before | 7 of 17 failed | 7 of 17 failed |
| After | 17 passed | 17 passed |

The 7: reading with `doms` and with body composition, each outside and inside the sandbox; the repeated workout; the lost edit; the reported journey.

## Genuine edits are still saved

These cases passed before the fix and still pass:

- Every field of `Doms` (3), `BodyComposition` (11), `PainAreas` (2) and `StrengthBaseline` (4) is changed alone, in place, on a loaded account. Each time the row is written, the stamp moves and no other field of the element differs.
- A workout that changes only the date of a `doms` entry, or adds a muscle, moves the stamp.
- Changing one body composition value moves the stamp and keeps `doms`. Clearing the list moves it too.

One intended difference: logging the same muscle again on the same day saves the workout but no longer moves the account's `updated_at`, because nothing in the account changes. No main code reads that column of `user_profiles`.

## Full suite

Offline, on `c987113`, with both new classes included: 2172 tests in 123 classes, 0 failures, 0 errors, 1 skipped.

The skipped one is `RoutineWorkoutFlowIntegrationTest.workspaceGoldenFlowMatchesAdapterAndHiddenWrite`. It needs golden files from the wider workspace that are not in this worktree, and is unrelated to this change.

## Not changed

`workout_sessions.doms` holds the same `Doms` type, so the fix covers it as well, but that was not measured.

`FinalRoutinePayload`, `RoutineBlock`, `Prescription`, `RoutineGenerateRequest` and `AiRoutineResponse` also have no `equals` and are stored as JSON in `routine_drafts` and `routine_finals`. Those tables have no `updated_at`, and nothing was reported or measured there. By the same mechanism a writable transaction that loads such a row probably sends an unneeded UPDATE. It is worth a separate check.

## Running it

```
./gradlew --offline test --tests '*AccountStampTest' --tests '*AccountStampMariaTest'
```

The MariaDB class needs `FC_STAMP_PASSWORD` in the environment and is skipped without it (checked). It only uses schema `isolated_stamp` at `127.0.0.1:33981`, drops nothing and can be repeated. The schema was empty before these runs and now holds Flyway's tables and synthetic rows.
