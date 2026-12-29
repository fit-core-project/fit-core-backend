package com.fitcore.api.global.auth.email;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import jakarta.annotation.PreDestroy;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import org.springframework.stereotype.Component;

import com.fitcore.api.infrastructure.mail.MailDeliveryException;
import com.fitcore.api.infrastructure.mail.TransactionalMail;
import com.fitcore.api.infrastructure.mail.TransactionalMail.Message;

/**
 * 이메일 로그인의 안내 메일. 뒤에서 보내므로 응답 시간으로 계정이 있는지 알 수 없고 DB 트랜잭션을 붙잡지도 않는다.
 * 보내지 못한 메일은 다시 보내지 않는다. 사용자가 새 코드를 받는다. 주소와 코드는 로그에 남기지 않는다.
 */
@Slf4j
@Component
@RequiredArgsConstructor
class EmailNotifier {
    private static final int THREADS = 2;
    private static final int WAITING = 200;

    private final TransactionalMail mail;
    private final ThreadPoolExecutor executor = new ThreadPoolExecutor(
        THREADS, THREADS, 1, TimeUnit.MINUTES, new ArrayBlockingQueue<>(WAITING),
        Thread.ofPlatform().name("email-notifier-", 0).daemon().factory());

    /** 코드를 만들기 전에 확인한다. 계정이 있는지와 상관없이 답이 같다. */
    void requireAvailable() {
        if (!mail.configured()) {
            throw EmailAuthException.mailUnavailable();
        }
    }

    void code(EmailChallengeStore.Purpose purpose, String email, String code) {
        String action = switch (purpose) {
            case SIGNUP -> "회원가입";
            case RESET -> "비밀번호 재설정";
            case LINK -> "이메일 로그인 연결";
        };
        submit(new Message(email, "[FitCore] " + action + " 확인 코드",
            action + " 확인 코드: " + code.substring(0, 4) + "-" + code.substring(4) + "\n\n"
                + EmailChallengeStore.VALID_FOR.toMinutes() + "분 안에 입력해 주세요. 코드는 한 번만 쓸 수 있습니다.\n"
                + "직접 요청하지 않았다면 이 메일을 무시하고, 코드를 다른 사람에게 알려 주지 마세요."));
    }

    /** 가입하거나 비밀번호를 바꾸려 했지만 이 주소에는 다른 방법으로 로그인하는 계정이 있다. */
    void existingAccount(String email) {
        submit(new Message(email, "[FitCore] 이미 가입된 이메일입니다",
            "이 이메일로 가입된 FitCore 계정이 있습니다. 전에 쓰던 방법(이메일 또는 소셜 로그인)으로 로그인해 주세요.\n"
                + "소셜 로그인으로 들어온 다음 내 정보에서 이메일 로그인을 연결할 수 있습니다.\n\n"
                + "직접 요청하지 않았다면 이 메일을 무시해 주세요."));
    }

    void passwordChanged(String email) {
        submit(new Message(email, "[FitCore] 비밀번호가 바뀌었습니다",
            "FitCore 이메일 로그인의 비밀번호가 바뀌었고, 이 로그인으로 열려 있던 화면은 모두 로그아웃되었습니다.\n"
                + "직접 바꾸지 않았다면 바로 비밀번호를 다시 설정하고 메일 계정의 보안을 확인해 주세요."));
    }

    /** 보낼 메일이 없을 때도 같은 길을 지나 답이 달라지지 않게 한다. */
    void nothing() {
        submit(null);
    }

    private void submit(Message message) {
        try {
            executor.execute(() -> deliver(message));
        } catch (RejectedExecutionException e) {
            log.warn("event=email_rejected reason=queue_full");
            throw EmailAuthException.mailUnavailable();
        }
    }

    private void deliver(Message message) {
        if (message == null) {
            return;
        }
        try {
            mail.send(message);
        } catch (MailDeliveryException e) {
            log.warn("event=email_failed reason={}", e.getReason());
        } catch (RuntimeException e) {
            // 문구에 주소나 본문이 들어 있을 수 있어 종류만 남긴다.
            log.warn("event=email_failed reason={}", e.getClass().getSimpleName());
        }
    }

    @PreDestroy
    void stop() throws InterruptedException {
        executor.shutdown();
        if (!executor.awaitTermination(5, TimeUnit.SECONDS)) {
            executor.shutdownNow();
        }
    }
}
