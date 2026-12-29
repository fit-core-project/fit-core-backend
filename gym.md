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
