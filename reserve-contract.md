# External test reservation contract

An owner-approved part of the existing prepaid cycle (`fitcore-prepaid-20261229`) that is set aside for tests run
outside this ledger. It is a reservation, not a charge: no usage row, receipt or settlement is created for it.

## Response: `GET /api/admin/ai-budget`

One optional field is added. Every other field keeps its name and type.

| Field | Type | Meaning |
|---|---|---|
| `externalTestReservationUsd` | decimal string, e.g. `"5.00"` | Amount stored in the ledger. **Omitted** when nothing is stored, when the settings are unconfirmed or invalid (`cycleId` is `null` and every amount is `"0.00"`), and always in the grant mode. |

- The amount is already inside `externalUsd` and `usedPercent`, and already deducted from `remainingUsd` and from both
  `pools[].remainingUsd`. **Do not subtract it again and do not add it to `externalUsd`.**
- `grantUsd` and `pools[].limitUsd` do not change. `committedUsd` and `heldUsd` do not include it.
- Example with 44.08 approved, 1.00 held and 5.00 reserved: `externalUsd` `"5.00"`, `heldUsd` `"1.00"`,
  `remainingUsd` `"38.08"`, both pools `remainingUsd` `"38.08"`.
- Start external tests only when the field is present, shows the approved amount, and `state` is not `OFF`.
- Configured but not stored: `state` `OFF`, `remainingUsd` `"0.00"`, `blockReason` `CYCLE_CONFLICT` (or the earlier
  existing reason, such as `CYCLE_EXPIRED`). There is no new `blockReason` value.

## Setting

`fit.trainer.cost.prepaid.external-test-reservation-usd`
(`FIT_TRAINER_COST_PREPAID_EXTERNAL_TEST_RESERVATION_USD`)

- Property absent: behaviour is unchanged.
- Valid: `0.01` to `5.00`, at most two decimals. Blank, zero, malformed, unresolved or larger closes the budget with
  `CONFIG_INVALID`. Read only in `PREPAID` mode.
- Applied once at startup under the ledger lock, only when the budget is enabled, verified and valid and the matching
  cycle is already stored. It never creates a cycle and never changes any other cycle term.
- Applied only if the increase fits what is left after stored external use and all `HELD`, `UNKNOWN` and `SETTLED`
  amounts in both pools. Otherwise nothing is written and new paid calls are refused. Settlement still works.
- The refusal lasts until a restart in which the amount fits, or in which the property is removed.
- If the cycle is not stored yet, restarting with the property never recovers, because only a normal paid call stores
  the cycle. Start without the property, let one call register the cycle, then restart with the property.
- Restarting with the same value does nothing. A lower value, or removing the property, does not release what is stored.
