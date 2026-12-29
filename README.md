# Fit Core Backend

Spring Boot API for Fit Core.

## Requirements

- Java 21
- Gradle wrapper included in this repository
- MariaDB for local runtime
- Redis for local runtime features that use refresh-token/session storage
- AI server running on `http://localhost:8000` when routine generation is exercised

Tests use the existing H2 test profile and do not require local MariaDB or Redis.

## Environment

The default active profile is `local` through `src/main/resources/application.properties`.

For local boot, provide OAuth client variables. Demo placeholder values are enough if you are not exercising social login.

PowerShell:

```powershell
$env:GOOGLE_CLIENT_ID="demo"
$env:GOOGLE_CLIENT_SECRET="demo"
$env:KAKAO_CLIENT_ID="demo"
$env:KAKAO_CLIENT_SECRET="demo"
$env:NAVER_CLIENT_ID="demo"
$env:NAVER_CLIENT_SECRET="demo"
```

Bash:

```bash
export GOOGLE_CLIENT_ID=demo
export GOOGLE_CLIENT_SECRET=demo
export KAKAO_CLIENT_ID=demo
export KAKAO_CLIENT_SECRET=demo
export NAVER_CLIENT_ID=demo
export NAVER_CLIENT_SECRET=demo
```

Local database defaults are defined in `src/main/resources/application-local.properties`:

```properties
spring.datasource.url=jdbc:mariadb://localhost:3307/fit_core
spring.datasource.username=root
spring.datasource.password=1234
ai.server.url=http://localhost:8000/api/ai
```

Change these values in local configuration if your MariaDB port, database, or credentials differ.

## AI traffic

Set `AI_BASE_URL` to the FastAPI root. Only FastAPI needs the provider key.
The backend appends `/api/ai` once, disables retries and redirects, and uses these timeouts.

| Setting | Default | Effective range |
| --- | --- | --- |
| AI_CONNECT_TIMEOUT_SECONDS | 3 | 1–5 seconds |
| AI_RESPONSE_TIMEOUT_SECONDS | 65 | 1–75 seconds, capped at 45 for STT. Health and paid readiness reads use 2 seconds. |

With `fit.trainer.cost.mode=PREPAID`, every AI request that uses a paid model first asks FastAPI at
`GET /internal/ai/paid-readiness`. Without a clear yes for that feature the request ends with 503 `AI_NOT_READY`
before any limit, reservation or record. The whole check is capped at 3 seconds. See [contract.md](contract.md).

Authenticated AI POSTs and routine generation share rolling request limits per JVM.

| Scope | 60 seconds | 24 hours |
| --- | --- | --- |
| User | AI_USER_PER_MINUTE (12) | AI_USER_PER_DAY (120) |
| Instance | AI_GLOBAL_PER_MINUTE (60) | AI_GLOBAL_PER_DAY (1500) |

Local throttling returns 429 with Retry-After. Restarts reset counters.
For multiple replicas enforce a combined budget at the gateway or provider as well.

AI JSON requests are capped at 128 KiB. Text and questions allow 4000 characters.
History allows 12 user or assistant turns of up to 2000 characters each.
The text endpoints do not accept image attachments. STT accepts an audio_file up to
8 MiB within a 9 MiB multipart request.

## Owner admin

There is one admin and no demo or test login. Every `/api/admin/**` and `/api/dev/**` request is
checked against the database; the legacy `user_profiles.role` column grants nothing.

| Setting | Value |
| --- | --- |
| APP_TRAINER_MASTER_ENABLED | `true` to turn the admin on (default `false`) |
| APP_TRAINER_MASTER_PROVIDER | `kakao`, the only accepted value |
| APP_TRAINER_MASTER_SUBJECT | The exact Kakao user id |

The account that signs up or logs in with that Kakao id becomes the admin, so the setting survives a
data reset. Google and Naver logins linked to that account have the same access while they stay linked.
With the setting off or invalid, ordinary accounts keep working and admin routes return 403.

### Owner sandbox

The owner, and nobody else, can use the app as one synthetic trainer or ten synthetic members. It needs no
extra setting. `POST /api/v1/admin/sandbox` creates the accounts that are missing and changes no existing one, the request
header `X-FitCore-Sandbox: TRAINER|MEMBER_1|...|MEMBER_10` selects one for a single request, and leaving the header out is
the exit. `POST /api/v1/admin/sandbox/enter` instead gives a token of at most 15 minutes for one of them, used without
the header ([sandbox-enter-contract.md](sandbox-enter-contract.md)). These accounts have no login of their own, they
connect only to each other, and administration does not list them.
AI used inside is real use: it counts against the owner's own daily limits and the shared budget,
and `POST /api/v1/admin/sandbox/reset` never gives any back. See [contract.md](contract.md).

## Build

Windows:

```powershell
.\gradlew.bat build
```

macOS/Linux:

```bash
./gradlew build
```

## Test

Windows:

```powershell
.\gradlew.bat test
```

macOS/Linux:

```bash
./gradlew test
```

## Run Locally

Windows:

```powershell
.\gradlew.bat bootRun
```

macOS/Linux:

```bash
./gradlew bootRun
```

Default URL:

```text
http://localhost:8080
```

Swagger/OpenAPI:

```text
http://localhost:8080/swagger-ui/index.html
http://localhost:8080/v3/api-docs
```

## Main Commands

```bash
./gradlew test      # run unit/integration tests with test profile
./gradlew build     # compile, test, and package
./gradlew bootRun   # start local API server
```

Use `.\gradlew.bat` instead of `./gradlew` on Windows PowerShell.

## Project Notes

- Domain code lives under `src/main/java/com/fitcore/api/domain/`.
- AI integration lives under `src/main/java/com/fitcore/api/infrastructure/ai/`.
- Global auth/error/config code lives under `src/main/java/com/fitcore/api/global/`.
- Public request DTOs should stay separate from AI adapter DTOs.
- Tests should use `src/test/resources/application-test.yml`.

## Common Issues

- If `bootRun` fails on datasource connection, confirm MariaDB is running and the `fit_core` database exists.
- If OAuth properties fail on startup, set the six OAuth environment variables shown above.
- If routine generation fails, confirm the AI server is running at `ai.server.url`.
