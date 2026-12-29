# FC29 mail contract

Outgoing mail only. Nothing here stores codes, checks codes or decides who may receive mail. That belongs to the auth
module. No migration, no new table.

## Frontend: `GET /api/v1/auth/email/status`

Public, no login, no body, no parameters.

| Status | Body | When |
|---|---|---|
| 200 | `{"available": true}` | Mail is switched on and every setting is present and well formed |
| 200 | `{"available": false}` | Anything else |

- `available` is the only field. The reason for `false` is never given.
- `true` means configured. It does not prove that Amazon SES accepts the credentials, so a send can still fail.
- Call it without an `Authorization` header. Hide email signup, password reset and email linking when it is `false`, and
  also when the call fails.
- There is no error body of its own. Only `GET` is public.

## Required wiring (integrator)

`SecurityConfig` is not edited here. **Until this line is added the endpoint answers `401` to a visitor without a login.**
Add it next to the other public auth routes, before `anyRequest()`:

```java
.requestMatchers(HttpMethod.GET, "/api/v1/auth/email/status").permitAll()
```

### Dependency cache

`spring-boot-starter-mail` needs `org.eclipse.angus:angus-mail:2.0.5` at runtime. Only its `.pom` was in the offline
Gradle cache, not the `.jar`, so with this `build.gradle` **every** `./gradlew --offline test` fails with `No cached
version available for offline mode`, on any branch. Compiling still works. Run this once with network access:

```bash
./gradlew test --tests 'com.fitcore.api.infrastructure.mail.*'
```

## Backend: bean `fitcoreMail`

`com.fitcore.api.infrastructure.mail.FitcoreMail`

```java
public boolean available()
public void send(String to, String subject, String text) // throws RuntimeException
```

- `send` handles one recipient and plain text, and returns after SES has accepted the message. It does not retry.
- Every failure is the same `RuntimeException`: one fixed message, no cause, nothing about the address, the text, the
  settings or the SMTP reply. This covers mail being off, a refused argument and a failed delivery.
- `to` must be one bare ASCII address of at most 254 characters. Lists, display names, spaces, line breaks and other
  control characters are refused, never cleaned up. `.invalid` addresses, which sandbox and withdrawn accounts have, are
  refused too.
- `subject`: 1 to 150 characters, no control characters or line breaks.
- `text`: 1 to 10,000 characters. Line breaks and tabs are allowed, other control characters are not.
- The mail module logs nothing. Callers must not log the address, the subject or the text either.

### Messages: `FitcoreMailMessages`

Same package. Each returns `Message(String subject, String text)` in Korean.

| Method | Use |
|---|---|
| `signup(String code, int validMinutes)` | Confirm the address at signup |
| `passwordReset(String code, int validMinutes)` | Reset the password |
| `accountLink(String code, int validMinutes)` | Link the address to the account that is logged in |
| `existingUser()` | Signup was tried with an address that already has an account. Contains no code |

`code` is 4 to 128 characters of `A-Z a-z 0-9 _ -`. It appears in the text only, never in the subject. Links are not
supported, because mail scanners open them and would use up a one-use value. An invalid code or a `validMinutes` below 1
is an `IllegalArgumentException` that does not contain the code.

```java
var message = FitcoreMailMessages.signup(code, 10);
fitcoreMail.send(address, message.subject(), message.text());
```

### What the auth module has to do

- Make the code random, store only its hash, expire it after `validMinutes`, accept it once and limit the attempts.
- Limit sends per address and per client. `send` has no limit of its own.
- Call `send` outside a database transaction. It blocks, for a stalled server up to the timeouts below.
- Answer a signup request the same way whether or not the address is registered, and send `existingUser()` in the
  registered case. The answer to a password reset must not show whether an account exists.
- In tests, replace the bean with a mock.

## Settings

| Variable | Default | Meaning |
|---|---|---|
| `APP_MAIL_ENABLED` | `false` | Only `true` switches mail on |
| `APP_MAIL_FROM` | empty | Sender, one bare address verified in SES |
| `APP_MAIL_SMTP_USERNAME` | empty | SES SMTP user name |
| `APP_MAIL_SMTP_PASSWORD` | empty | SES SMTP password (not the AWS secret access key) |

A missing or malformed value leaves mail off and the application starts normally.

Not configurable: `email-smtp.ap-northeast-2.amazonaws.com`, port `587`, login required, STARTTLS required, TLS 1.2 or
1.3, certificate and host name checked. If any of these fails, no login and no message is sent. `spring.mail.*` has no
effect on this bean.
