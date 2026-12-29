package com.fitcore.api.domain.trainer.credit;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * AI 호출이 쓰는 크레딧. hold 와 close 는 AiBudgetService 가 V22 잠금을 얻은 트랜잭션 안에서만 부르므로 금액 예약과 함께
 * 커밋되거나 함께 취소된다. 누가 낼지는 부르는 쪽이 정하고, 어느 회원의 호출인지는 받지도 저장하지도 않는다.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class TrainerCreditLedger {
    private final JdbcTemplate jdbc;

    private record Charge(String trainerId, long amount, String status) {
    }

    /** 잠그지 않고 본 잔액이라 참고용이다. 쓸 수 있는지는 hold 가 정한다. 지급받은 적이 없으면 0 */
    public long available(String trainerId) {
        return jdbc.queryForList("SELECT available FROM trainer_credit_accounts WHERE trainer_id = ?", Long.class,
            trainerId).stream().findFirst().orElse(0L);
    }

    /**
     * 이 기능의 크레딧을 묶는다.
     *
     * @return 잔액이 모자라면 false. 이때는 아무것도 바꾸지 않는다.
     */
    public boolean hold(String reservationId, String trainerId, String feature, Instant now) {
        int amount = CreditTariff.price(feature);
        LocalDateTime at = utc(now);
        // 조건을 갱신과 한 문장으로 확인하므로 동시에 회수해도 음수가 되지 않는다.
        if (jdbc.update("UPDATE trainer_credit_accounts SET available = available - ?, held = held + ?, updated_at = ?"
            + " WHERE trainer_id = ? AND available >= ?", amount, amount, at, trainerId, amount) != 1) {
            return false;
        }
        jdbc.update("INSERT INTO trainer_credit_charges (reservation_id, trainer_id, amount, tariff_version, status,"
                + " created_at) VALUES (?, ?, ?, ?, 'HELD', ?)",
            reservationId, trainerId, amount, CreditTariff.VERSION, at);
        return true;
    }

    /**
     * 묶은 크레딧을 확정하거나 돌려준다. 몇 번을 불러도 한 번만 움직이고, 면제된 호출이면 아무 일도 없다.
     *
     * @param used 모델을 부르지 않았다고 확인됐을 때만 false. 돌려준 뒤에 썼다고 바뀌면 다시 가져온다.
     */
    public void close(String reservationId, boolean used, Instant now) {
        List<Charge> found = jdbc.query(
            "SELECT trainer_id, amount, status FROM trainer_credit_charges WHERE reservation_id = ?",
            (rs, row) -> new Charge(rs.getString("trainer_id"), rs.getLong("amount"), rs.getString("status")),
            reservationId);
        if (found.isEmpty()) {
            return;
        }
        Charge charge = found.getFirst();
        LocalDateTime at = utc(now);
        if (charge.status().equals("HELD")) {
            // 트레이너 계정이 이미 삭제됐으면 바꿀 잔액이 없다.
            jdbc.update("UPDATE trainer_credit_accounts SET held = held - ?, available = available + ?,"
                    + " spent = spent + ?, updated_at = ? WHERE trainer_id = ?",
                charge.amount(), used ? 0 : charge.amount(), used ? charge.amount() : 0, at, charge.trainerId());
        } else if (charge.status().equals("RETURNED") && used) {
            int taken = jdbc.update("UPDATE trainer_credit_accounts SET available = available - ?, spent = spent + ?,"
                    + " updated_at = ? WHERE trainer_id = ? AND available >= ?",
                charge.amount(), charge.amount(), at, charge.trainerId(), charge.amount());
            if (taken == 0) {
                log.warn("event=trainer_credit_not_retaken");
                return;
            }
        } else {
            return;
        }
        jdbc.update("UPDATE trainer_credit_charges SET status = ?, closed_at = ? WHERE reservation_id = ?",
            used ? "SPENT" : "RETURNED", at, reservationId);
    }

    private static LocalDateTime utc(Instant value) {
        return LocalDateTime.ofInstant(value, ZoneOffset.UTC).truncatedTo(ChronoUnit.MICROS);
    }
}
