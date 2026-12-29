# Weight equipment: notes for the integration worker

Implements the GYM section of `api.md` v1. Code is in `domain/weight/gym`, table `weight_equipment` in V30.

## Central registration still needed

None of these files belong to this branch, so they are unchanged here.

| Where | Add | Until then |
| --- | --- | --- |
| `OwnerSandboxStore.CASCADING_RECORDS` | `Map.entry("weight_equipment", List.of("user_id"))` | `SandboxResetCoverageTest` fails, and a sandbox reset keeps the equipment |
| `SandboxFilter.ALLOWED` | `/api/weight/**` | Personas get 403 `SANDBOX_ROUTE_BLOCKED` |

The withdrawal purge needs nothing: the table follows `user_profiles` with ON DELETE CASCADE.

## `WeightEquipmentService.current(exerciseId, equipmentId)`

Always reads the signed-in user. Keys equal the `Equipment` fields. `unitKg` is a `BigDecimal`, `weightsKg` an ascending
`List<BigDecimal>` without duplicates.

| equipmentId | Result |
| --- | --- |
| `null` | The equipment selected for this exercise, or an empty map |
| Own, same exercise | That equipment, selected or not |
| Unknown, someone else's, or registered for another exercise | `BusinessException` NOT_FOUND (404), never an empty map |

An empty `weightsKg` means that no list was registered. Use `unitKg` alone.

## Units (V34)

`unit` says what the kilograms are: `KG` total load, `PER_HAND_KG` one hand, `ASSIST_KG` assistance. `null` is unknown.

| Request | Result |
| --- | --- |
| POST without `unit`, or with `null` | `KG` |
| PUT without `unit`, or with `null` | Unchanged, also when it is unknown |
| PUT with the stored `unit` | 200 |
| PUT with any other `unit`, also on equipment of unknown unit | 409, nothing is changed. Register the equipment again |
| Anything but the three values | 400 |

Equipment from before V34 stays `null`. A unit never changes, so an equipment id always means one unit, also for old results.

`/recommend` and `weightRecommendation` return `unit`, always present: the equipment's unit, or `BODYWEIGHT`, `SECONDS` or
`KG` from the history when no equipment is selected. Timed exercises are always `SECONDS`. `weightKg` is never converted, and
it is null whenever `unit` is null. `recent` only holds kilograms of the same unit. New reasons for a null weight:

| Code | Meaning |
| --- | --- |
| `UNIT_UNKNOWN` | The equipment's unit is unknown, or the exercise is also registered per hand or assisted. Workouts do not store the equipment, so their kilograms could then be either |
| `UNIT_MISMATCH` | The recorded sets, or a working set in `previousSets`, are not in this unit |
| `TRAINER_UNIT_UNKNOWN` | A trainer weight or limit has no unit, so it is not applied to `PER_HAND_KG` or `ASSIST_KG` |

- `previousSets[].unit` is optional and takes the `unit` of the response. Without it a set counts as `KG` only. A client has
  to send it for `PER_HAND_KG` and `ASSIST_KG`, or the next set gets `UNIT_MISMATCH`.
- Per-hand and assisted numbers need sessions in `history` that carry this equipment's `equipmentId` and the same `unit`.
  Workouts have neither, so there is no such number until equipment-specific results are added to the history.
- `WeightFeedbackService.record` receives `unit`. It is not stored yet.
- V33 is on another branch. Merge it before V34 is deployed: Flyway refuses a V33 that arrives after V34.

### Merging `feature/weight-fusion-1229` (read at 7cdc08c)

Without these changes per-hand and assisted equipment just gets no number. The first one also closes a gap: results of a
deleted per-hand machine would otherwise be read as `KG`.

- `ActualFacts` gives every session the unit of the workout history, so results on per-hand equipment are called `KG`. A
  session with an `equipmentId` needs the unit of that equipment (join `weight_equipment.unit`), and null if the equipment is
  gone or its unit is null. `ActualFacts.kilograms()` drops numbers when the workouts are not `KG` and has to follow.
- `TodaySets` builds `PreviousSet` without `unit`. `flagged` has to pass `set.unit()` on, and results reported today need the
  unit of their equipment.

## Behaviour that `api.md` leaves open

- Everything except `selected` is required. `selected` and `sharedWithTrainer` must be JSON booleans.
- `selected` omitted: a new equipment is not selected, an existing one keeps its state. Changing `exerciseId` drops the
  selection unless `selected` is `true`. Deleting the selected equipment selects nothing else.
- Limits: `gymName` and `alias` 100 characters, `exerciseId` 128, 200 weights, 200 equipments per user (then 409).
  Weights and `unitKg` are 0.01 to 500 kg, rounded to two decimals like `workout_sets.weight_kg`.
- `GET /members/{memberId}/equipment` needs an approved active link and at least one live `WORKOUT` share on that link,
  checked before and after the read. Every refusal is the same 403 `U004`, also for a member that does not exist.
- `sharedWithTrainer` is one flag per equipment, not per trainer. Any trainer the member links to **and** shares a workout
  with sees the flagged equipment.
