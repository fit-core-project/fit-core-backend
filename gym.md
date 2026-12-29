# Weight equipment and load units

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

For feedback, the server checks the original machine identifier before interpreting a load with its immutable unit. Deleting a machine never converts its results to generic kilograms.

## Behaviour that `api.md` leaves open

- Everything except `selected` and `unit` is required. `selected` and `sharedWithTrainer` must be JSON booleans.
- `selected` omitted: a new equipment is not selected, an existing one keeps its state. Changing `exerciseId` drops the
  selection unless `selected` is `true`. Deleting the selected equipment selects nothing else.
- Limits: `gymName` and `alias` 100 characters, `exerciseId` 128, 200 weights, 200 equipments per user (then 409).
  Weights and `unitKg` are 0.01 to 500 kg, rounded to two decimals like `workout_sets.weight_kg`.
- `GET /members/{memberId}/equipment` needs an approved active link and at least one live `WORKOUT` share on that link,
  checked before and after the read. Every refusal is the same 403 `U004`, also for a member that does not exist.
- `sharedWithTrainer` is one flag per equipment, not per trainer. Any trainer the member links to **and** shares a workout
  with sees the flagged equipment.
