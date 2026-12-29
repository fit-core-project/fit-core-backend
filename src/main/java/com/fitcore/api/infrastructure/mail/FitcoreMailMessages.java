package com.fitcore.api.infrastructure.mail;

import java.util.regex.Pattern;

/**
 * 인증 메일의 제목과 본문. 닉네임처럼 사용자가 정한 값은 넣지 않는다.
 *
 * <p>제목은 잠금 화면에 보이므로 코드는 본문에만 쓴다. 메일 검사기가 링크를 먼저 열어 한 번 쓰는 값을 써 버릴 수
 * 있어 링크 대신 코드만 받는다.
 */
public final class FitcoreMailMessages {
    private static final Pattern CODE = Pattern.compile("[A-Za-z0-9_-]{4,128}");

    private FitcoreMailMessages() {
    }

    public record Message(String subject, String text) {
    }

    public static Message signup(String code, int validMinutes) {
        return verification("[Fit Core] 이메일 인증 코드", "Fit Core 가입에 필요한 이메일 인증 코드예요.",
            code, validMinutes, "코드를 입력하지 않으면 가입되지 않아요.");
    }

    public static Message passwordReset(String code, int validMinutes) {
        return verification("[Fit Core] 비밀번호 재설정 코드", "Fit Core 비밀번호를 다시 정하는 데 필요한 인증 코드예요.",
            code, validMinutes, "코드를 입력하지 않으면 비밀번호는 바뀌지 않아요.");
    }

    public static Message accountLink(String code, int validMinutes) {
        return verification("[Fit Core] 이메일 연결 코드", "Fit Core 계정에 이 이메일을 연결하는 데 필요한 인증 코드예요.",
            code, validMinutes, "코드를 입력하지 않으면 연결되지 않아요.");
    }

    /** 이미 가입된 주소로 가입을 시도했을 때. 화면에는 가입 여부를 알리지 않고 주소의 주인에게만 알린다. */
    public static Message existingUser() {
        return new Message("[Fit Core] 이미 가입된 이메일이에요", """
            이 이메일로 Fit Core 가입 요청이 들어왔어요.
            이미 가입된 계정이 있어서 새 계정은 만들지 않았어요.

            본인이 요청했다면 전에 쓰던 방법으로 로그인해 주세요.
            비밀번호를 잊었다면 로그인 화면에서 다시 정할 수 있어요.

            직접 요청하지 않았다면 이 메일을 무시해 주세요. 계정은 바뀌지 않았어요.
            """);
    }

    private static Message verification(
        String subject, String purpose, String code, int validMinutes, String withoutCode) {
        if (code == null || !CODE.matcher(code).matches() || validMinutes < 1) {
            throw new IllegalArgumentException("Invalid verification code or validity");
        }
        return new Message(subject, """
            %s

            인증 코드: %s

            요청한 화면에 이 코드를 입력해 주세요. %d분 안에 한 번만 쓸 수 있어요.
            다른 사람에게 알려 주지 마세요. Fit Core는 전화나 메시지로 코드를 묻지 않아요.

            직접 요청하지 않았다면 이 메일을 무시해 주세요. %s
            """.formatted(purpose, code, validMinutes, withoutCode));
    }
}
