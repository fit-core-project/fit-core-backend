# Weight actuals in the next recommendation (feature/weight-fusion-1229)

`/recommend` and routine weights now use what the member reported through `POST /api/weight/feedback`. No endpoint,
request or response field changed. `WeightEngine` is untouched. No consent is created or needed: a member's own results are
used only for that member, and separately from the opt-in analytics.

## Schema and facade additions

- V33: `weight_recommendations.sleep_hours DECIMAL(4,2) NULL`, `readiness VARCHAR(8) NULL`. Old rows stay null.
- `WeightFeedbackService.record` accepts two more optional keys: `sleepHours`, `readiness` (`LOW/NORMAL/HIGH`). Only what the
  request itself said is stored. They are health data: not in `GET /feedback`, the trainer bridge or analytics.
- `WeightHistoryService.current` has extra keys only when there is something to say:
  - top level `today`: working sets reported today for which no workout is saved yet
  - `condition.sleepHours`, `condition.readiness`: last values reported earlier today (KST)
  - session `painReported` (true / false), set `limitKg`, `recent[].equipmentId`
  - `history` has the 10 workouts plus up to 10 sessions per machine from days without a workout
- Callers must pass `history` through `WeightEvidence.forEquipment(sessions, equipmentId)` before the engine.

## Rules

- Load is only an actual weight with actual reps of a `WORKING` (or untyped) set. A decision without actuals is nothing.
  Warm-up, drop, assisted and forced sets only contribute pain.
- One day counts once. If a workout of that exercise is saved for the day, its sets are the load, and actuals only add
  flags. It is tied to a machine only if every working set matches an actual on that machine; otherwise it stays unknown.
- A known different machine is never used for load. An unknown machine stays unknown, as before. A machine record older
  than 7 days does not outrank newer records on an unknown machine.
- `kg` is used only when the workout history already says the unit is `KG`.
- Pain reported today: blocked, on every machine. Earlier pain lowers the weight until a later set says `pain: false` or
  7 days pass with a newer session. After pain, failure or bad form at some weight, heavier earlier records are not used.
- `stopReason` counts as pain, failure or bad form by its words. `reason` is not read.

## Known limits

- The day of an actual is `recorded_at`, the first time the result was saved. If only the decision was sent first and the
  actuals on a later day, they count for the first day, and may not pair with the workout of the later day.
