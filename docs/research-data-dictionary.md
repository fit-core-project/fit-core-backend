# Research data dictionary

Dictionary version: `2026-12-29.1`. The same content is served by `GET /api/v1/research/dictionary`.
`ResearchDictionaryTest` fails if this file and the code disagree on versions, limits, columns or metrics.

## What it is for

For later statistical analysis only. Do not use it for AI training or advertising, do not try to identify members, and do
not combine it with other data about individuals. Files that were downloaded are outside the server: whoever downloads one
must store it safely and delete it when the analysis is done.

## Where the numbers come from

- One row is one metric for one week (Monday to Sunday, KST) and one research purpose.
- Only members who opted in to that purpose are included. The opt-in must have been given before the week began and must
  still be in effect when the week is calculated.
- Trainers, admins, suspended or withdrawn accounts and the synthetic accounts of the owner sandbox are never included.
- A record counts only if its date is in the week and it was entered after the week began. Anything entered before the
  opt-in, or dated before it, is never used.
- Each member gives one value per metric. It is limited to the range below and all members have equal weight.
- A week is calculated once, normally on the Monday after it ends, and never again. A later withdrawal does not change it,
  but the member is left out of every week calculated afterwards.
- Weeks are deleted from the server after 730 days.

## When a value is hidden

`suppressed` is `true`, and `contributors` and `mean` are empty, if any of these is true:

- fewer than 10 members have a value
- all members have the same value, so the mean would give away each of them
- one member makes up more than half of the total

The file does not say which one applies. A suppressed value is not zero. Leave it out instead of replacing it.

There are no breakdowns by sex, age, exercise, food or any other attribute, no individual records and no identifiers.

## Columns of the CSV export

| Column | Type | Meaning |
|---|---|---|
| `purpose` | code | `TRAINING`, `NUTRITION` or `RECOMMENDATION` |
| `week_start` | date | Monday of the week, KST |
| `week_end` | date | Sunday of the week, KST |
| `metric` | code | Metric code, see below |
| `unit` | text | Unit of `mean` |
| `suppressed` | boolean | `true` if the value cannot be shown safely |
| `contributors` | integer | Members with a value, rounded down to a multiple of 5. Empty if suppressed |
| `mean` | decimal | Mean of one value per member, rounded to the step below. Empty if suppressed |
| `notice_version` | text | Version of the consent notice in effect |
| `dictionary_version` | text | Version of this dictionary when the week was calculated |

UTF-8 without a byte order mark, comma separated, CRLF line ends, header in the first line. No value needs quoting.

## Metrics

| Metric | Purpose | Unit | Range per member | Rounded to | One value per member |
|---|---|---|---|---|---|
| `workout_days` | `TRAINING` | days | 0-7 | 0.5 | Distinct dates with a workout record |
| `working_sets` | `TRAINING` | sets | 0-200 | 1 | Sets recorded as working sets. Warm-up and other set types are not counted |
| `workout_minutes` | `TRAINING` | minutes | 0-300 | 5 | Average duration of one workout. Workouts without a duration are left out |
| `diet_log_days` | `NUTRITION` | days | 0-7 | 0.5 | Distinct dates with a diet record |
| `kcal_per_logged_day` | `NUTRITION` | kcal | 0-6000 | 50 | Recorded energy divided by the dates with a diet record. Unrecorded meals are missing |
| `protein_per_logged_day` | `NUTRITION` | g | 0-400 | 5 | Recorded protein divided by the dates with a protein value |
| `recommendation_results` | `RECOMMENDATION` | results | 0-200 | 1 | Weight recommendations made and answered in the week |
| `recommendation_adopted` | `RECOMMENDATION` | percent | 0-100 | 5 | Share of those that were accepted unchanged |

Members without any matching record that week have no value for the metric. They are not counted as zero.

## Limits of the analysis

- Members choose to take part, so the values do not represent all members.
- The members behind each metric and week can differ. Do not subtract or add values across them.
- Records entered after the week was calculated are missing.
- Grouping, limits and rounding lower the risk of identifying someone but do not give a mathematical guarantee such as
  differential privacy.

## Changing it

If a metric, limit or column changes, raise `ResearchDictionary.VERSION` and update this file. If a purpose starts to use
another kind of record, or a value quoted in a notice changes, also raise that purpose's version in `ResearchPurpose`, which
asks every member to opt in again.
