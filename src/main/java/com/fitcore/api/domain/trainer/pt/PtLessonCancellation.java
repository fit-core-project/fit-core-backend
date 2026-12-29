package com.fitcore.api.domain.trainer.pt;

import lombok.RequiredArgsConstructor;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.fitcore.api.domain.trainer.sessions.PtSessionLocks;

/**
 * 연결을 일시정지하거나 해제하는 트랜잭션 안에서 남은 예약을 취소한다. 권한은 부르는 쪽이 이미 확인했다.
 *
 * <p>멈춘 시각까지 끝난 수업은 건드리지 않는다. 그 수업은 정산(PtSettlementService)이 맡고, 두 쪽이 같은 시각으로 나누므로
 * 어느 수업도 양쪽에 걸리거나 빠지지 않는다. 진행 중인 수업도 취소한다. 남겨 두면 정산도 취소도 할 수 없다.
 *
 * <p>빈은 PT 플래그가 모두 켜졌을 때만 있으므로 ObjectProvider 로 받아야 한다.
 */
@Service
@RequiredArgsConstructor
@ConditionalOnProperty(name = {"fit.trainer.enabled", "fit.trainer.pt.enabled"}, havingValue = "true")
public class PtLessonCancellation {
    private static final ZoneId KST = ZoneId.of("Asia/Seoul");

    private final NamedParameterJdbcTemplate jdbc;

    /**
     * 끝나지 않은 대기·확정 예약을 모두 CANCELLED 로 바꾸고 버전을 올린다. 행을 지우지 않으며, 다시 불러도 이미 취소한
     * 예약은 바꾸지 않는다.
     *
     * <p>예약을 만들거나 수락하는 쪽은 모두 연결 행을 먼저 잠근다. 그 행을 쥔 채로 취소해야 도중에 새 예약이 끼어들지 못한다.
     * 부르는 쪽이 이미 잠갔으면 바로 지나간다. 계정은 연결보다 먼저 잠그는 순서라 여기서 잠그지 않는다.
     *
     * @param stoppedAt paused_at 이나 revoked_at 에 저장한 바로 그 시각
     * @return 이번에 취소한 예약 수
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public int cancelUnfinished(String linkId, Instant stoppedAt) {
        // 종료 시각은 분 단위라 초 아래를 버려도 끝났는지는 같다. TIME 컬럼과 소수 초를 비교하지 않으려는 것이다.
        LocalDateTime stopped = LocalDateTime.ofInstant(stoppedAt, KST).truncatedTo(ChronoUnit.SECONDS);
        MapSqlParameterSource params = new MapSqlParameterSource("linkId", linkId)
            .addValue("date", stopped.toLocalDate())
            .addValue("time", stopped.toLocalTime())
            .addValue("now", LocalDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.MILLIS));
        PtSessionLocks.acquire(() -> jdbc.queryForList(
            "SELECT link_id FROM trainer_links WHERE link_id = :linkId FOR UPDATE", params, String.class));
        return PtSessionLocks.acquire(() -> jdbc.update("UPDATE trainer_pt_appointments"
            + " SET status = 'CANCELLED', version = version + 1, updated_at = :now"
            + " WHERE link_id = :linkId AND status IN ('PENDING', 'CONFIRMED')"
            + " AND (appointment_date > :date OR (appointment_date = :date AND end_time > :time))", params));
    }
}
