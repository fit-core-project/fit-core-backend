package com.fitcore.api.infrastructure.mail;

import java.util.function.BiFunction;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import com.fitcore.api.infrastructure.mail.FitcoreMailMessages.Message;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class FitcoreMailMessagesTest {
    private static final String CODE = "482913";

    static Stream<Arguments> verifications() {
        return Stream.of(
            verification(FitcoreMailMessages::signup, "인증", "가입"),
            verification(FitcoreMailMessages::passwordReset, "비밀번호 재설정", "비밀번호"),
            verification(FitcoreMailMessages::accountLink, "연결", "연결"));
    }

    private static Arguments verification(
        BiFunction<String, Integer, Message> create, String subject, String purpose) {
        return Arguments.of(create, subject, purpose);
    }

    @ParameterizedTest
    @MethodSource("verifications")
    void verificationSaysWhatTheCodeIsForAndHowLongItLasts(
        BiFunction<String, Integer, Message> create, String subject, String purpose) {
        Message message = create.apply(CODE, 10);

        assertThat(message.subject()).startsWith("[Fit Core] ").contains(subject).doesNotContain(CODE)
            .doesNotContain("\n", "\r");
        assertThat(message.text()).containsOnlyOnce(CODE).contains("인증 코드: " + CODE + "\n", purpose)
            .contains("10분 안에 한 번만", "다른 사람에게 알려 주지 마세요", "직접 요청하지 않았다면")
            .doesNotContain("%", "http");
    }

    @Test
    void existingUserNoticeHasNoCodeOrLink() {
        Message message = FitcoreMailMessages.existingUser();

        assertThat(message.subject()).startsWith("[Fit Core] ").contains("이미 가입된");
        assertThat(message.text()).contains("이미 가입된 계정", "새 계정은 만들지 않았어요", "로그인")
            .doesNotContain("인증 코드", "http", "@");
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"123", "482913\r\nBcc: other@fitcore.test", "482913\n", "482 913", "https://fitcore.test/x",
        "<b>482913</b>", "사팔이구일삼"})
    void refusesValuesThatAreNotCodesWithoutRepeatingThem(String code) {
        assertThatThrownBy(() -> FitcoreMailMessages.signup(code, 10))
            .isExactlyInstanceOf(IllegalArgumentException.class).hasMessage("Invalid verification code or validity");
    }

    @Test
    void refusesCodesThatHaveAlreadyExpired() {
        assertThatThrownBy(() -> FitcoreMailMessages.passwordReset(CODE, 0))
            .isExactlyInstanceOf(IllegalArgumentException.class).hasMessage("Invalid verification code or validity");
    }
}
