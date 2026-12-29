package com.fitcore.api.domain.trainer.sandbox;

import lombok.RequiredArgsConstructor;

import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.fitcore.api.domain.trainer.account.AccountRole;

/**
 * 소유자 샌드박스의 합성 회원 열 명에게 PT 등록, 수업 결과, 예약을 넣는다. 내용은 {@link CoachPtPlan} 이 정한다.
 *
 * <p>PtAppointmentService 는 지난 시간을 예약하지 못하고 당사자의 로그인이 있어야 하므로 V24, V25 에 새 행을 직접 넣는다. 고치거나
 * 지우는 문장은 없다. 숫자는 저장하지 않으며 화면은 운영 코드가 이 행들로 계산한 값을 보여 준다.
 *
 * <p>소유자를 확인하고 계정을 잠근 트랜잭션 안에서만 부를 수 있다. 부르는 쪽의 확인을 믿지 않고 합성 계정, 열린 연결, 빈 기록을 다시
 * 보며, 하나라도 다르면 아무것도 넣지 않고 예외로 그 트랜잭션 전체를 되돌린다.
 */
@Component
@RequiredArgsConstructor
class CoachPtFixture {
    private static final ZoneId KST = ZoneId.of("Asia/Seoul");

    private final NamedParameterJdbcTemplate jdbc;
    private Clock clock = Clock.system(KST);

    @Transactional(propagation = Propagation.MANDATORY)
    void seed(CoachFixture data) {
        // 자정을 넘겼으면 지난 수업과 다음 주가 어긋난다.
        require(LocalDate.ofInstant(clock.instant(), KST).equals(data.baseDate()), "The base date is not today.");
        Set<Integer> numbers = data.members().stream().map(CoachFixture.Member::number).collect(Collectors.toSet());
        require(data.members().size() == CoachPtPlan.MEMBERS && numbers.equals(
            IntStream.rangeClosed(1, CoachPtPlan.MEMBERS).boxed().collect(Collectors.toSet())), "Ten members are required.");
        requireSyntheticAccounts(data);
        requireOpenLinks(data);
        requireNoHistory(data);
        data.members().forEach(member -> insert(data, member, CoachPtPlan.of(member.number(), data.baseDate())));
    }

    /** 실제 계정과 다른 소유자의 계정은 sandbox_owner_id 가 달라 여기서 걸린다. 소유자 본인도 그렇다. */
    private void requireSyntheticAccounts(CoachFixture data) {
        Map<String, String> expected = new HashMap<>();
        data.members().forEach(member -> expected.put(member.userId(), AccountRole.MEMBER.name()));
        expected.put(data.trainerId(), AccountRole.TRAINER.name());
        Map<String, String> found = jdbc.query("SELECT u.user_id, u.account_role FROM user_profiles u"
                    + " WHERE u.user_id IN (:ids) AND u.sandbox_owner_id = :ownerId AND u.is_deleted = 0"
                    + " AND u.status = 'ACTIVE' AND NOT EXISTS"
                    + " (SELECT 1 FROM social_accounts s WHERE s.user_id = u.user_id)",
                new MapSqlParameterSource("ids", expected.keySet()).addValue("ownerId", data.ownerId()),
                (rs, row) -> Map.entry(rs.getString("user_id"), rs.getString("account_role"))).stream()
            .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
        require(expected.size() == CoachPtPlan.MEMBERS + 1 && found.equals(expected), "Synthetic accounts are required.");
    }

    private void requireOpenLinks(CoachFixture data) {
        Map<String, String> expected = new HashMap<>();
        data.members().forEach(member -> expected.put(member.linkId(), member.userId()));
        Map<String, String> found = jdbc.query("SELECT link_id, member_id FROM trainer_links WHERE link_id IN (:links)"
                    + " AND trainer_id = :trainerId AND active_marker = 1 AND revoked_at IS NULL",
                new MapSqlParameterSource("links", expected.keySet()).addValue("trainerId", data.trainerId()),
                (rs, row) -> Map.entry(rs.getString("link_id"), rs.getString("member_id"))).stream()
            .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
        require(expected.size() == CoachPtPlan.MEMBERS && found.equals(expected), "Open links are required.");
    }

    /** 끝난 연결에 남은 기록이 하나만 있어도 거절한다. 트레이너의 기록까지 비어 있어야 겹치는 예약도 없다. */
    private void requireNoHistory(CoachFixture data) {
        List<String> ids = data.members().stream().map(CoachFixture.Member::userId).collect(Collectors.toList());
        ids.add(data.trainerId());
        MapSqlParameterSource params = new MapSqlParameterSource("ids", ids)
            .addValue("links", data.members().stream().map(CoachFixture.Member::linkId).toList());
        for (String table : List.of("trainer_pt_appointments", "trainer_pt_session_events")) {
            Long rows = jdbc.queryForObject("SELECT COUNT(*) FROM " + table
                + " WHERE trainer_id IN (:ids) OR member_id IN (:ids) OR link_id IN (:links)", params, Long.class);
            require(rows != null && rows == 0, "PT history must be empty.");
        }
    }

    private void insert(CoachFixture data, CoachFixture.Member member, CoachPtPlan plan) {
        jdbc.batchUpdate("INSERT INTO trainer_pt_appointments (appointment_id, link_id, trainer_id, member_id,"
                + " appointment_date, start_time, end_time, status, version, created_at, updated_at) VALUES (:id, :linkId,"
                + " :trainerId, :memberId, :date, :start, :end, :status, :version, :createdAt, :updatedAt)",
            plan.lessons().stream().map(lesson -> party(data, member)
                .addValue("id", lesson.id())
                .addValue("date", lesson.date())
                .addValue("start", lesson.start())
                .addValue("end", lesson.end())
                .addValue("status", lesson.confirmed() ? "CONFIRMED" : "PENDING")
                .addValue("version", lesson.version())
                .addValue("createdAt", utc(lesson.createdAt()))
                .addValue("updatedAt", utc(lesson.updatedAt()))).toArray(MapSqlParameterSource[]::new));
        jdbc.batchUpdate("INSERT INTO trainer_pt_session_events (event_id, link_id, ledger_version, request_id, member_id,"
                + " trainer_id, kind, quantity, deducted, appointment_id, appointment_version, lesson_ended_at, created_at)"
                + " VALUES (:id, :linkId, :version, :requestId, :memberId, :trainerId, :kind, :quantity, :deducted,"
                + " :appointmentId, :appointmentVersion, :lessonEndedAt, :createdAt)",
            plan.events().stream().map(event -> {
                CoachPtPlan.Lesson lesson = event.lesson();
                return party(data, member)
                    .addValue("id", UUID.randomUUID().toString())
                    .addValue("version", event.version())
                    .addValue("requestId", UUID.randomUUID().toString())
                    .addValue("kind", event.kind())
                    .addValue("quantity", event.quantity())
                    .addValue("deducted", event.deducted())
                    .addValue("appointmentId", lesson == null ? null : lesson.id())
                    .addValue("appointmentVersion", lesson == null ? null : lesson.version())
                    .addValue("lessonEndedAt", lesson == null ? null : utc(lesson.date().atTime(lesson.end())))
                    .addValue("createdAt", utc(event.createdAt()));
            }).toArray(MapSqlParameterSource[]::new));
    }

    private static MapSqlParameterSource party(CoachFixture data, CoachFixture.Member member) {
        return new MapSqlParameterSource("linkId", member.linkId())
            .addValue("trainerId", data.trainerId()).addValue("memberId", member.userId());
    }

    /** 예약 날짜와 시각은 KST 그대로, 나머지 시각은 UTC 로 저장한다. */
    private static LocalDateTime utc(LocalDateTime kst) {
        return kst.atZone(KST).withZoneSameInstant(ZoneOffset.UTC).toLocalDateTime();
    }

    /** 식별자는 넣지 않는다. */
    private static void require(boolean condition, String reason) {
        if (!condition) {
            throw new IllegalStateException(reason);
        }
    }
}
