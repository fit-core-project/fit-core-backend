package com.fitcore.api.domain.trainer.credit;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.IntFunction;

import org.springframework.jdbc.core.JdbcTemplate;

import com.fitcore.api.domain.trainer.ApprovedLinkFixture;
import com.fitcore.api.domain.trainer.privacy.ConsentPurpose;

/** 크레딧을 낼 수 있는 합성 트레이너와 그 트레이너의 활성 회원. 연결은 fit.trainer.enabled 를 켠 테스트에서만 인정된다. */
public final class CreditFixture {
    private CreditFixture() {}

    /** 트레이너의 잔액. V50 의 세 칸이다. */
    public record Balance(long available, long held, long spent) {
        /** 한 번도 지급받지 않았거나 지급받은 뒤 아무도 쓰지 않은 잔액 */
        public static Balance of(long available) {
            return new Balance(available, 0, 0);
        }
    }

    /** 이력을 남기지 않는 지급. 지급과 이력 자체는 TrainerCreditAdminTest 가 본다. */
    public static void fund(JdbcTemplate jdbc, String trainerId, long credits) {
        if (jdbc.update("UPDATE trainer_credit_accounts SET available = available + ? WHERE trainer_id = ?",
            credits, trainerId) == 0) {
            jdbc.update("INSERT INTO trainer_credit_accounts (trainer_id, available, held, spent, updated_at)"
                + " VALUES (?, ?, 0, 0, '2026-12-01 00:00:00')", trainerId, credits);
        }
    }

    /** 두 계정의 지금 epoch 로 승인된 연결을 만든다. 두 계정의 역할은 이미 정해져 있어야 한다. */
    public static String connect(JdbcTemplate jdbc, String trainerId, String memberId) {
        if (jdbc.queryForObject("SELECT COUNT(*) FROM trainer_privacy_consents WHERE user_id = ?"
            + " AND purpose = 'SERVICE'", Integer.class, memberId) == 0) {
            assertThat(jdbc.update("INSERT INTO trainer_privacy_consents (user_id, purpose, granted, notice_version,"
                    + " access_epoch) SELECT user_id, 'SERVICE', 1, ?, access_epoch FROM user_profiles WHERE user_id = ?",
                ConsentPurpose.SERVICE.version(), memberId)).isOne();
        }
        String link = UUID.randomUUID().toString();
        assertThat(jdbc.update("INSERT INTO trainer_links (link_id, trainer_id, member_id, trainer_epoch, member_epoch,"
            + " created_at) SELECT ?, t.user_id, m.user_id, t.access_epoch, m.access_epoch, '2026-12-01 00:00:00'"
            + " FROM user_profiles t JOIN user_profiles m ON m.user_id = ? WHERE t.user_id = ?",
            link, memberId, trainerId)).isOne();
        ApprovedLinkFixture.approve(jdbc, link);
        return link;
    }

    /** 연결 해제. 신청과 연결을 함께 닫는다. */
    public static void release(JdbcTemplate jdbc, String linkId) {
        jdbc.update("UPDATE trainer_memberships SET status = 'RELEASED', open_marker = NULL,"
            + " closed_at = '2026-12-02 00:00:00' WHERE link_id = ?", linkId);
        jdbc.update("UPDATE trainer_links SET revoked_at = '2026-12-02 00:00:00', active_marker = NULL"
            + " WHERE link_id = ?", linkId);
    }

    /** 잔액 행이 없으면 0 */
    public static Balance balance(JdbcTemplate jdbc, String trainerId) {
        return jdbc.query("SELECT available, held, spent FROM trainer_credit_accounts WHERE trainer_id = ?",
            (rs, row) -> new Balance(rs.getLong(1), rs.getLong(2), rs.getLong(3)), trainerId)
            .stream().findFirst().orElse(Balance.of(0));
    }

    /** 계정을 지운 뒤에 남는 FK 없는 동의와, 합성 계정이 남긴 이력과 차감을 지운다. */
    public static void clean(JdbcTemplate jdbc, String userId) {
        jdbc.update("DELETE FROM trainer_privacy_consents WHERE user_id = ?", userId);
        jdbc.update("DELETE FROM trainer_credit_charges WHERE trainer_id = ?", userId);
        jdbc.update("DELETE FROM trainer_credit_adjustments WHERE trainer_id = ?", userId);
    }

    /** 일마다 스레드를 하나씩 두고 한꺼번에 시작해, 결과를 순서대로 돌려준다. */
    public static <T> List<T> together(int count, IntFunction<Callable<T>> work) throws Exception {
        CyclicBarrier start = new CyclicBarrier(count);
        ExecutorService workers = Executors.newFixedThreadPool(count);
        try {
            List<Future<T>> running = new ArrayList<>();
            for (int i = 0; i < count; i++) {
                Callable<T> task = work.apply(i);
                running.add(workers.submit(() -> {
                    start.await(30, TimeUnit.SECONDS);
                    return task.call();
                }));
            }
            List<T> results = new ArrayList<>();
            for (Future<T> result : running) {
                results.add(result.get(60, TimeUnit.SECONDS));
            }
            return results;
        } finally {
            workers.shutdownNow();
        }
    }
}
