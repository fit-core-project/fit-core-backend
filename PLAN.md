# Coach intent planner: contract with the AI host (PC)

The backend asks the AI host to let the model pick **one tool name** for a coach question. The question itself, chat
history, names, IDs, dates and records are never sent. Only two lists of fixed English words are.

## 0. Capability probe (free, always first)

Before any count, reservation or `POST`, the backend asks the existing readiness route with one extra header:

```
GET {AI_BASE_URL}/internal/ai/paid-readiness
X-Fitcore-Internal-Token: <same token>
X-Fitcore-Coach-Plan: 1
```

The path is at the host root, **not** under `/api/ai`. It is the one the backend already uses for all paid routes.

```json
{"paidReady": true, "readyFeatures": ["WORKOUT"], "coachPlanVersion": 1}
```

- Add `"coachPlanVersion": 1` (a JSON integer, not `"1"` or `1.0`) **only** when the request has `X-Fitcore-Coach-Plan: 1`,
  `POST /api/ai/coach-plan` is installed and `WORKOUT` is ready. Otherwise leave the field out.
- Without that header, answer exactly as today. The backend never sends it for any other route.
- The probe must not call a model or cost anything. It is bounded to 3 seconds, asked once per question, never cached.
- Anything else (field missing, other type or value, `WORKOUT` not ready, `paidReady` not `true`, any status but 200,
  redirect, timeout) means no `POST`, no daily count and no reservation. The planner answers `null`.
- The backend never passes `coachPlanVersion` on. `GET /api/v1/ai/readiness` is unchanged.

## 1. Request

```
POST {AI_BASE_URL}/api/ai/coach-plan
Content-Type: application/json
Accept: application/json
X-Fitcore-Internal-Token: <FITCORE_AI_INTERNAL_TOKEN, same as the other paid POST calls>
X-Fitcore-Reservation-Id: <lowercase UUID>
X-Fitcore-Model: <exact model to call>
X-Fitcore-Max-Input: <integer>
X-Fitcore-Max-Output: <integer>
```

```json
{"version": 1, "concepts": ["BENCH", "TREND"], "candidates": ["BENCH_TREND", "PLATEAU"]}
```

| Field | Rule |
|---|---|
| `version` | Always `1`. |
| `concepts` | 1 to 16 distinct values of: `PT REMAINING SCHEDULE UNBOOKED WORKOUT INACTIVE ATTENDANCE BENCH TREND PLATEAU ENERGY DEFICIT PROTEIN TARGET BODY GUIDE` |
| `candidates` | 1 to 12 distinct values of: `GUIDE PT_BALANCE PT_UNSCHEDULED INACTIVE AGENDA ATTENDANCE WORKOUT_DATES BENCH_TREND PLATEAU CALORIE_DEFICIT PROTEIN_GOAL BODY_TREND` |

The AI host must check the token (constant time) before reading the body, and answer 4xx **without calling a model** for
any other field, value, type, duplicate, or a body over 2 KB. `UNKNOWN` is never sent: "nothing fits" is an empty answer.

## 2. What the AI host does

1. Claim the reservation as it does for the other paid routes, with feature `WORKOUT` and the header values unchanged:
   `CLAIM|unixSeconds|nonce|reservationId|WORKOUT|model|maxInput|maxOutput`. No approval, no model call.
2. Make **one** model call with real tool calling: one function tool per candidate, tool name = candidate, no parameters
   (`{"type":"object","properties":{},"additionalProperties":false}`), tool choice `auto`, no parallel tool calls.
   Tool descriptions are fixed text on the AI host. The user message contains only the `concepts` words.
3. No retry, no second model, no fallback rule. Do not turn text output into a tool name.
4. Keep output at or below `min(X-Fitcore-Max-Output, 128)` tokens and input at or below `X-Fitcore-Max-Input`.
   Answer within 10 seconds.
5. Do not store or log the body, the token or the model's text.

Suggested fixed tool descriptions:

| Tool | Description |
|---|---|
| `GUIDE` | How to use an app feature |
| `PT_BALANCE` | Remaining PT sessions of the selected member |
| `PT_UNSCHEDULED` | Members with no upcoming PT booking |
| `INACTIVE` | Members with no recent workout |
| `AGENDA` | PT schedule for a period |
| `ATTENDANCE` | PT attendance of the selected member |
| `WORKOUT_DATES` | Days on which the selected member worked out |
| `BENCH_TREND` | Bench press change over time |
| `PLATEAU` | Whether bench press or volume has stopped rising |
| `CALORIE_DEFICIT` | Energy intake against expenditure |
| `PROTEIN_GOAL` | Protein intake against the target |
| `BODY_TREND` | Body measurement change over time |

## 3. Response

Status exactly `200`, `Content-Type: application/json`, at most 1 KB:

```json
{"version": 1, "toolCalls": [{"name": "BENCH_TREND", "arguments": {}}]}
```

- `toolCalls` is what the model really returned. Nothing chosen: `"toolCalls": []`.
- Exactly these fields. Extra fields, duplicate keys, a second call, non-empty `arguments` or a name that was not in
  `candidates` make the backend discard the answer.

Receipt headers, the same as for the other paid routes, each exactly once:

```
X-Fitcore-Reservation-Id: <echo of the request value>
X-Fitcore-Usage: SETTLED
X-Fitcore-Input-Tokens: <positive integer, at most X-Fitcore-Max-Input>
X-Fitcore-Output-Tokens: <positive integer, at most X-Fitcore-Max-Output>
```

- The backend accepts a tool only with a `SETTLED` receipt. `UNUSED` means no model ran, so there is no AI selection.
- `UNUSED` (no token headers) releases the money only with status 200. Any other status, including 4xx and 404, keeps the
  **whole** reservation charged. If no model was called, prefer `200` + `UNUSED` + `"toolCalls": []`.

## 4. Money and limits (backend)

Nothing new was added to the ledger. The call goes through the same `aiRestClient` interceptor as every paid call:

- **Reserved as `WORKOUT`, pool `MEMBER`**, because the ledger and the dispatch claim know only four features. The caps are
  the configured `WORKOUT` ones (at most 32,768 input and 1,536 output tokens). The maximum cost is reserved before the
  call and settled from the receipt.
- The prepaid ceiling applies unchanged: at most USD 44.08, which is 80% of the USD 55.10 confirmed balance, so the 20%
  that is kept back can never be reserved.
- Counts one `WORKOUT` request (15 per account and day, shared with workout logging), one account and one global request.
- Works only in prepaid mode with complete local settings. In the free-grant mode, or with an incomplete prepaid setup, the
  host cannot be probed, so this route stays closed. Other routes behave as before.
- One AI call per incoming request, never inside a transaction, no retry, no redirect.

## 5. Switch and order of rollout

`fit.trainer.help.planner-enabled` (`FIT_TRAINER_HELP_PLANNER_ENABLED`), default `false`, on top of
`fit.trainer.enabled` and `fit.trainer.help.enabled`.

The order no longer matters for money: a host without the route fails the probe in section 0 and costs nothing. Only a host
that says it has the route and then answers the `POST` with an error keeps that one `WORKOUT` reservation charged.

## 6. For the integration

`String CoachIntentPlanner.select(List<String> concepts, List<String> candidates)`

- Returns one of `candidates`, or `null`. It never throws for a refusal. `mode` may be `AI` only when it is not `null`.
- One value outside the two lists above means nothing is sent. `UNKNOWN` is accepted in `candidates` but never sent or
  returned.
- It checks active trainer and role epoch for the signed-in user. It does not see `linkId`: the chosen tool must still
  check the link and consent itself.
- The verified owner acting as the synthetic `TRAINER` (`X-FitCore-Sandbox: TRAINER`) is allowed, on that persona's own
  daily counts and the same money. A sandbox login for any account that is not that owner's synthetic trainer is refused.
  The public demo is refused.
- Call it outside a transaction, and only when the local rules cannot decide: it uses up a daily count.
- The per-minute limiter (`AiRequestLimiter`, registered in `WebConfig`) does not cover `/api/trainer/help/ask`. Until that
  path is added there, only the daily and money limits bound this call.
</content>
