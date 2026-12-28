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

## AI traffic and demo access

Set `AI_BASE_URL` to the FastAPI root. Only FastAPI needs the provider key.
The backend appends `/api/ai` once, disables retries and redirects, and uses these timeouts.

| Setting | Default | Effective range |
| --- | --- | --- |
| AI_CONNECT_TIMEOUT_SECONDS | 3 | 1–5 seconds |
| AI_RESPONSE_TIMEOUT_SECONDS | 65 | 1–75 seconds, capped at 45 for STT. Health reads use 2 seconds. |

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

Production demos default off. For an intentional demo set `APP_AUTH_DEMO_TOKEN_ENABLED=true`
alongside the frontend demo flag. Demos can generate ephemeral routines, use STT and
read the exercise catalog. They have no shared private account history.
Demo administration requires the local profile and explicit `APP_AUTH_DEMO_TOKEN_ADMIN_ENABLED=true`.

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
