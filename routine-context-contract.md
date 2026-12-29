# Routine context contract

What the backend adds to the existing internal call `POST {AI_BASE_URL}/api/ai/generate-routine`, so the AI host can
build a routine without reading the member's rows itself. Same internal token, reservation and model headers as before.

```json
{
  "userId": "<current account>",
  "routineContext": {
    "version": 1,
    "actorId": "<same value as userId>",
    "profile": null,
    "recentSets": []
  }
}
```

- The backend always sends it. It has no switch for the file catalog mode: the AI host requires it only in that mode and
  can ignore it otherwise.
- Exactly these four keys. `version` is the integer `1`. `profile` is always present and `null` when there is no profile
  row. `recentSets` is always a list of 0 to 90 items.
- `profile` has exactly the fields of `UserProfileContext`, and each item of `recentSets` exactly those of
  `RecentSetRecord` (`fit-core-ai/engines/schemas.py`), all in snake_case. `pain_areas` items are
  `{"body_part", "side", "severity"}`. `strength_baseline` is an object whose keys are exercise ids and names, so its
  keys are data, not field names.

## Rules

- **Whose data:** the signed-in account, read by the server. With the sandbox header it is the synthetic account, and
  so is the usage count (`hotfix-contract.md`). Any id or context in a request body or query is ignored, on both
  `/api/routines/generate` and `/api/ai/generate-routine`.
- **Which sets:** `working` sets of the three latest sessions by workout date, newest recorded first. A session without
  working sets still counts as one of the three.
- **No history** is valid. **A failed read** answers 500 `SERVER_ERROR` before the daily count, the budget hold and the
  AI call. There is no fallback routine and no draft. The in-memory per-minute limiter runs earlier and does count it.
- **Privacy:** sent only. Not in the response, `routine_drafts` or logs. Pain and workout notes, birth date and body
  measurements are never sent.

## Differences from `engines/db_queries.py`

- One line per set. Its catalog join uses `OR`, and some catalog names appear twice, so one set could become two lines.
  Here the exercise is matched by id, then Korean name, then English name.
- `goal_type` and `split_type` are required strings there, but a member may not have chosen one. The backend then sends
  `generalFitness` and `custom`.
- A `strength_baseline` stored as an object is reduced to the four known fields of each usable entry. There it is passed
  on unchanged.
- The AI host refuses the whole request for a brace, line break or control character in any text and for more than 500
  baseline keys. Those characters are sent as spaces, a text with nothing left is left out, and further keys are dropped,
  so one odd exercise name cannot cost the member a call.
- Pain areas without a body part and unusable baseline items are left out instead of failing the request.
