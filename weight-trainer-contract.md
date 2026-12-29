# Trainer weight prescriptions: backend contract

Status: **IMPLEMENTED** on `feature/weight-trainer-1229` (migration V31, package `domain.weight.trainer`).
Paths and fields follow the shared `api.md`. This file records what that document leaves open.

## 1. When a trainer has access

All four must hold. Every one is read again on every request; nothing is cached.

1. The member turned sharing on for this trainer. Off by default, one trainer per member.
2. The trainer link is active (roles, suspension, epochs, approval and SERVICE consent).
3. The V16 sharing consent is the same one that was active when the member turned sharing on.
4. At least one `WORKOUT` share under that consent is live. `ROUTINE` and `DIET` shares do not count.

| What happens | Effect |
| --- | --- |
| Sharing turned off, or switched to another trainer | Closed at once. That trainer's prescriptions and notes are deleted |
| V16 consent, SENSITIVE or SERVICE withdrawn, or link ended | Closed at once. A new consent does not reopen it; the member must turn it on again and starts empty |
| The last live workout share ends (30-day expiry, revoked, or the workout edited or deleted) | Closed until the member shares a workout with that trainer again under the same consent. Prescriptions are kept |

## 2. Endpoints

Errors use the existing `ErrorResponse`. Every response is `Cache-Control: no-store`.

- `GET /sharing` returns the state that is actually in force. When off, `trainerId` is `null`.
- `PUT /sharing` with `enabled: false` needs only a login. `trainerId` is ignored.
- `PUT /sharing` with `enabled: true`:

| Status | Code | Meaning |
| --- | --- | --- |
| 400 | `WEIGHT_TRAINER_REQUIRED` | Several linked trainers and no `trainerId` |
| 403 | `ACCOUNT_ACCESS_DENIED` | Not an active member |
| 404 | `HTTP_404` | No active link with that trainer |
| 409 | `WEIGHT_WORKOUT_SHARE_REQUIRED` | No live workout share with that trainer |
| 409 | `WEIGHT_TRAINER_BUSY` | Lock not obtained; nothing was saved, retry |

- Trainer routes answer the same 404 for an unknown member, someone else's member, not opted in and revoked.
- `PUT` replaces the whole prescription. An omitted field is cleared, omitted `fixed` is `false`, and an `exerciseId` in the
  body is ignored. `DELETE` succeeds even when there is nothing to delete.
- Limits: weights above 0 up to 500 kg, `unitKg` up to 100, reps 1 to 50, RIR 0 to 10 with one decimal, `deloadPercent`
  above 0 and below 100, `note` 500 characters. At most 300 prescriptions per member (409 `WEIGHT_PRESCRIPTION_LIMIT`).
- Also 400: `fixed` without `weightKg`, `weightKg` above `maxWeightKg`, `minReps` above `maxReps`, or no value besides `fixed`.

## 3. For the orchestrator and integration worker

`WeightPrescriptionService` always exists, also while `fit.trainer.enabled` is off.

- `current(exerciseId)` uses the logged-in member. It returns an empty map when nothing applies, otherwise all 11 keys with
  `null` for unset values. Weights, `targetRir` and `deloadPercent` are `BigDecimal`, reps are `Integer`, `fixed` is
  `Boolean`, and `deloadUntil` is an ISO `String`.
- `deloadUntil` is a KST date and includes that day. After it, `current()` returns `null` for both deload values. The lists
  still show what the trainer saved.
- `deloadPercent` is only stored here. The orchestrator reads 10 as "10% lighter". Without `deloadUntil` it has no end date and
  is returned until the trainer changes or deletes it.
- `requireTrainerRead(memberId)` throws a 404 `ResponseStatusException`. Call it immediately before every read.
- Both suspend the caller's transaction, so they see a revocation that was just committed and cannot roll back the caller's
  work. They do not see the caller's own uncommitted changes. Inside an open transaction they need a second database
  connection, so prefer to call them before opening one.

Still to do centrally:

- [ ] `SandboxResetCoverageTest.CHILDREN`: add `weight_trainer_permissions` and `weight_trainer_prescriptions`. That test fails
      until then. The reset itself already removes both, through the foreign key from `trainer_links`.
- [ ] `SandboxFilter.ALLOWED`: add `/api/weight/**`. Until then every sandbox request to these routes is blocked.
- [ ] IDs for the frontend: see section 4.
- [ ] Before trainers can read feedback: this permission also opens `pain`, `formIssue` and the free-text `reason`, but the
      SENSITIVE and sharing notices tell members that pain and memos are not sent. Show a separate notice, or leave those
      fields out of the trainer response.
- [ ] Deletion cleanup: after a link ends or a consent is withdrawn, access is closed but the prescriptions and notes stay
      stored until the member turns sharing off or on again, or the link or an account is deleted.
- [ ] Release V30, V31 and V32 together. Flyway rejects a lower version that arrives after a higher one.
- [ ] Run V31 and the lock tests on MariaDB. Only H2 was used here, and it does not reproduce InnoDB deadlocks.

## 4. Open question: how clients get the IDs

These routes take `memberId`, and `PUT /sharing` takes `trainerId`. No existing member or trainer response returns either
one: links and memberships expose only `linkId`, `applicationId` and an alias. A trainer client therefore cannot build
`/members/{memberId}/...`, and a member with two trainers cannot choose one. Either an existing list must return the ID, or the
contract should use `linkId`.
