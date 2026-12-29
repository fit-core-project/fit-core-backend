# CONTRACT29: one active trainer per member, pause, resume, end, transfer

Branch `feature/fc29-active`, base `bd3db53`, migration `V38__trainer_relationships.sql`, 2026-12-29.

All paths need a login (`Authorization: Bearer`) and `fit.trainer.enabled=true`; with the flag off they do not exist (404).
Every response has `Cache-Control: no-store`. `SecurityConfig` is unchanged: `/api/trainer/**` already requires a login, and
the sandbox header `X-FitCore-Sandbox` already covers it. IDs in paths and bodies are lowercase UUIDs. Times are UTC ISO-8601.

## 1. Rules

1. A member has at most one trainer. A **paused** trainer still counts, so a new one needs an end or a transfer.
2. The rule is checked while the member's account row is locked, wherever a link is made: `MembershipService.approve`, and
   the sandbox connect. A new sign-up joins through the same `apply` and `approve`, so it follows the same rule.
3. Members who already have several trainers keep all of them. Nothing is ended or deleted automatically. They are marked
   `duplicate: true`, and no further trainer can be approved, resumed or transferred to until the member ends the extras.
4. `linkId` is the relationship ID. It is the same ID the sharing, coaching, PT and coach-help APIs already use.

## 2. Endpoints

| Method and path | Who | Success |
| --- | --- | --- |
| `GET /api/trainer/relationships` | member or trainer | 200 `RelationshipList` |
| `POST /api/trainer/relationships/{linkId}/pause` | either party | 200 `Relationship` |
| `POST /api/trainer/relationships/{linkId}/resume` | the member only | 200 `Relationship` |
| `POST /api/trainer/relationships/{linkId}/end` | either party | 200 `Relationship` |
| `POST /api/trainer/relationships/transfers` | the member only | 200 `Transfer` |
| `DELETE /api/trainer/relationships/transfers/{applicationId}` | the member only | 204 |

### RelationshipList

```json
{
  "role": "MEMBER",
  "relationships": [{
    "linkId": "0b0f7f0e-0000-4000-8000-000000000001",
    "status": "PAUSED",
    "partnerAlias": "코치A",
    "startedAt": "2026-12-01T03:00:00Z",
    "pausedAt": "2026-12-29T01:02:03.123456Z",
    "endedAt": null,
    "duplicate": false,
    "actions": ["RESUME", "END"]
  }],
  "transfers": [{
    "applicationId": "0b0f7f0e-0000-4000-8000-000000000002",
    "partnerAlias": "코치B",
    "fromLinkId": "0b0f7f0e-0000-4000-8000-000000000001",
    "fromAlias": "코치A",
    "status": "APPROVAL_REQUIRED"
  }],
  "resumeNoticeVersion": "2026-12-29.2"
}
```

- `role`: `MEMBER` or `TRAINER`, the caller's role.
- `status`: `ACTIVE`, `PAUSED` or `ENDED`. Open ones come first, then the newest.
- `partnerAlias`: nickname only, otherwise `트레이너` / `회원`. A trainer never sees the nickname of an `ENDED` member.
- `pausedAt`: set only while `PAUSED`. `endedAt`: may be null for `ENDED` when an account change ended it.
- `duplicate`: `true` only for a member who still has several open trainers. Always `false` for a trainer.
- `actions`: what this caller may press now, from `PAUSE`, `RESUME`, `END`. Do not derive it from `status`. A free seat is
  not checked here, so `RESUME` can still answer 409.
- `transfers`: the member's waiting applications that need a trainer change. Always `[]` for a trainer.
  `status` is `APPROVAL_REQUIRED` or `APPROVED`. `fromLinkId` and `fromAlias` are null when there are several open trainers;
  the member must end the extras first.
- `resumeNoticeVersion`: send this back on resume. Null for a trainer.

### Pause: no body

- From the next request on, sharing reads, coaching, coach help, PT, care and weight prescriptions answer 404 as if there were
  no connection, and lists leave the member out. Accepting a routine invite is 403, as for any unconnected member.
  `GET /api/trainer/links` leaves it out for both parties.
- `GET /api/trainer/members` and `/applications` show the new status `PAUSED` with `linkId: null`.
- The per-trainer sharing consent, shared items and coach-help permissions end. Comments on shared items go with them, as
  the sharing notice already promises. Coaching schedules, PT, credits, routines and the member's own records stay, and the
  schedules are visible again after resume.
- The trainer's seat is freed. Pausing again returns the same result.

### Resume

```json
{"confirmed": true, "noticeVersion": "2026-12-29.2"}
```

- `noticeVersion` is `resumeNoticeVersion` from the list. Do not hard-code it. Show the SERVICE notice (`GET /api/trainer/privacy/consents`) first.
- Needs a free seat. Sharing does **not** come back: the member agrees and approves items again through
  `PUT /api/trainer/shares/links/{linkId}/consent` and `POST /api/trainer/shares`.
- Resuming an active relationship returns the same result.

### End: no body

- Same effect as the existing `DELETE /api/trainer/links/{linkId}`, which still answers 204. It cannot be undone.
- The member keeps everything they recorded directly (workouts, diet, body), and the routines they received. PT and credit
  rows stay too. Sharing, comments, coaching schedules and their notices are deleted, as the SERVICE notice the member agreed
  to says.
- Works while paused, and after a role change. Ending again returns the same result.

### Transfer to another trainer

1. The member applies with the new trainer's code: existing `POST /api/trainer/members/applications`.
2. The new trainer cannot approve yet: `POST /api/trainer/members/{applicationId}/approve` is 409
   `TRAINER_MEMBER_HAS_TRAINER`, and nothing changes.
3. The member approves the change: `POST /api/trainer/relationships/transfers`

```json
{"applicationId": "...", "fromLinkId": "...", "confirmed": true}
```

   Response: one element of `transfers`, now `APPROVED`. The old trainer is still connected.
4. The new trainer approves with the same existing `approve`. In one transaction the old relationship ends and the new one
   starts. If anything fails, such as a full capacity, the old one stays exactly as it was.
5. Until step 4 the member can take it back with `DELETE .../transfers/{applicationId}` (also 204 when it was never
   approved) or by cancelling the application. After step 4 it answers 409 `TRAINER_MEMBERSHIP_INVALID_STATE`.

The approval is for that one old `linkId`. It does not cover a different trainer the member has by then.

## 3. Errors

Body: `{"status": 409, "error": "CONFLICT", "code": "...", "message": "..."}`.

| Status | `code` | When |
| --- | --- | --- |
| 400 | existing | broken JSON, `confirmed` is not `true`, a missing or malformed field |
| 401 / 403 | existing | not logged in / wrong role, suspended, demo account |
| 404 | existing | unknown, someone else's, or never approved. Not told apart |
| 409 | `TRAINER_MEMBER_HAS_TRAINER` | approve or resume: the member has another trainer. The trainer is not told who |
| 409 | `TRAINER_RELATIONSHIP_ENDED` | pause or resume of an ended relationship |
| 409 | `TRAINER_RELATIONSHIP_PAUSED` | approve of a paused relationship |
| 409 | `TRAINER_NOTICE_CHANGED` | resume with an old `noticeVersion`: reload the list and ask again |
| 409 | `TRAINER_TRANSFER_CHANGED` | `fromLinkId` is not the member's one open trainer any more |
| 409 | `TRAINER_CAPACITY_FULL`, `TRAINER_CAPACITY_NOT_SET` | approve or resume without a free seat |
| 409 | `TRAINER_MEMBERSHIP_INVALID_STATE` | the application is no longer waiting |

## 4. Changes to existing APIs

- `POST /api/trainer/members/{applicationId}/approve`: the two new 409s above. The success body is unchanged.
- `Membership.status` has one new value, `PAUSED`. It is never stored.
- Capacity (`activeCount`, `remaining`) leaves paused members out. The admin cannot set it below the active count, and
  resuming needs a seat again, so a reduction made during a pause is respected.

## 5. Wiring for other modules

- **No wiring is needed** for modules that already ask `TrainerLinks` or `TrainerMemberships`: paused is not active there.
- **Invite and sign-up**: make links only through `MembershipService.apply` and `approve`. Code that must insert one itself
  calls `TrainerMemberships.requireNoOtherTrainer(trainerId, memberId)` first, inside its own READ_COMMITTED transaction. It
  locks both accounts until commit and throws 409 `TRAINER_MEMBER_HAS_TRAINER`.
- **Never read `trainer_links.active_marker = 1` as access.** It stays 1 while paused. Also check `paused_at IS NULL`.
- **PT and credits**: rows are not touched by pause, end or transfer. A paused link's appointments do not block a slot, and
  they count again after resume, so PT must recheck overlaps itself if the trainer took other bookings meanwhile.
- **Migrations**: V38 adds `trainer_links.paused_at TIMESTAMP(6) NULL` and `trainer_memberships.transfer_link_id CHAR(36)
  NULL`. It changes no existing row and adds no unique key, because existing duplicates would make it fail.

- **Tests on other branches**: a test that connects one member to two trainers through the API now gets 409. Use
  `ApprovedLinkFixture.earlierTrainer(jdbc, trainerId, memberId)` for the second one, which stands for a member who had both
  before V38. A Spring test with `spring.flyway.target` below 38 also needs the V38 columns; see `OwnerSandboxUpgradeTest`.
- **Sandbox**: the owner's eleven synthetic accounts use the same endpoints. A reset connects all ten members again. Seeding
  is refused while one of them is paused.

Read-only check for existing duplicates before or after release. It changes nothing and returns no names:

```sql
SELECT COUNT(*) AS members_with_several_trainers FROM (
  SELECT m.member_id FROM trainer_memberships m JOIN trainer_links l ON l.link_id = m.link_id
  WHERE m.status = 'ACTIVE' AND l.active_marker = 1 AND l.revoked_at IS NULL
  GROUP BY m.member_id HAVING COUNT(DISTINCT m.trainer_id) > 1) d;
```

It counts stored rows, so it can include links that an account change has already made invalid.
