package com.fitcore.api.domain.trainer.inquiry;

import lombok.RequiredArgsConstructor;

import java.time.Clock;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.TemporalAdjusters;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import com.fitcore.api.domain.trainer.account.AccountAccessException;
import com.fitcore.api.domain.trainer.account.TrainerAccess;
import com.fitcore.api.domain.trainer.inquiry.CoachInsight.Topic;
import com.fitcore.api.domain.trainer.inquiry.EnergyEvidenceReader.Evidence;
import com.fitcore.api.domain.trainer.inquiry.EnergyEvidenceReader.Grant;
import com.fitcore.api.domain.trainer.inquiry.EnergyEvidenceReader.Kind;
import com.fitcore.api.domain.trainer.inquiry.PtScheduleReader.PtSummary;
import com.fitcore.api.domain.trainer.inquiry.PtScheduleReader.Status;
import com.fitcore.api.domain.trainer.link.TrainerLinks;
import com.fitcore.api.domain.trainer.privacy.TrainerConsent;
import com.fitcore.api.domain.trainer.share.ShareContract.ReceivedShareView;
import com.fitcore.api.domain.trainer.share.ShareContract.ShareContent;
import com.fitcore.api.domain.trainer.share.ShareItemType;
import com.fitcore.api.domain.trainer.share.TrainerShareService;
import com.fitcore.api.global.error.ErrorCode;
import com.fitcore.api.global.error.exception.BusinessException;

/**
 * 담당 회원에 대한 정해진 질문 세 가지에 답한다. 건강 기록 테이블은 직접 읽지 않고, 공유 확인을 거치는
 * TrainerShareService 와 PT·에너지 근거 어댑터만 쓴다. 질문과 답은 저장하거나 로그로 남기지 않는다.
 *
 * <p>역할·연결·동의를 읽기 전과 답하기 직전에 모두 확인한다. 읽는 사이 끝난 연결의 답은 내보내지 않는다.
 * <br>트랜잭션을 열지 않는다. MariaDB 의 REPEATABLE READ 로 묶이면 뒤의 확인이 방금 커밋된 철회를 보지 못한다.
 */
@Service
@ConditionalOnProperty(prefix = "fit.trainer", name = {"enabled", "help.enabled"}, havingValue = "true")
@RequiredArgsConstructor
public class CoachInquiryService {
    static final String WORKOUT_SOURCE = "회원이 공유한 운동 기록 (공유한 기록만 집계, 공유가 끝난 기록 제외)";
    static final String PT_SOURCE = "PT 캘린더의 확정·대기 예약";
    static final String ENERGY_SOURCE = "공유된 하루 전체 섭취량과 총소모 추정치";

    private static final ZoneId KST = ZoneId.of("Asia/Seoul");
    /** 소문자 UUID. 대소문자만 다른 값이 DB 에서 같은 연결로 잡히지 않게 한다. */
    private static final String LINK_ID = "[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}";
    /** 단위 착오처럼 사람의 하루일 수 없는 값만 거르는 넉넉한 한계다. 정상 범위나 권장량이 아니며 화면에 쓰지 않는다. */
    private static final int MAX_DAILY_KCAL = 20_000;
    private static final int MIN_DAILY_EXPENDITURE_KCAL = 500;

    private final TrainerAccess access;
    private final TrainerLinks links;
    private final TrainerConsent consent;
    private final TrainerShareService shares;
    private final ObjectProvider<PtScheduleReader> ptReaders;
    private final ObjectProvider<EnergyEvidenceReader> energyReaders;

    private Clock clock = Clock.system(KST);

    /** 확인할 때의 상대와 권한·동의 세대. 끊겼다가 바로 이어져도 세대가 달라 같지 않다. */
    private record Party(String memberId, long trainerEpoch, long memberEpoch, OptionalLong sensitiveEpoch) {
    }

    public CoachInsight answer(String userId, String linkId, String topicName) {
        Topic topic = Topic.of(topicName);
        Party party = enter(userId, linkId, topic);
        LocalDate today = LocalDate.now(clock.withZone(KST));
        CoachInsight insight = switch (topic) {
            case WORKOUT_DATES -> workoutDates(userId, linkId, today);
            case PT_NEXT_WEEK -> ptNextWeek(linkId, today);
            case ENERGY_DEFICIT -> energyDeficit(userId, linkId, party, today);
        };
        if (!party.equals(enter(userId, linkId, topic))) throw notFound();
        return insight;
    }

    /**
     * 남의 연결, 끝난 연결, 없는 동의는 모두 같은 404 이고 트레이너가 아니면 403 이다. 다만 PT 는 답하는데 운동은 404 라면
     * 담당 트레이너는 민감정보 동의가 없다는 것을 짐작할 수 있다. 동의가 없으면 거절하라는 계약을 따른 결과다.
     */
    private Party enter(String userId, String linkId, Topic topic) {
        // epoch 를 먼저 읽어야 그 사이의 변경이 무효 쪽으로 처리된다 (TrainerAccess).
        long trainerEpoch = access.epoch(userId);
        access.requireTrainer(userId);
        if (linkId == null || !linkId.matches(LINK_ID) || !links.active(linkId)
            || !userId.equals(links.trainerId(linkId))) {
            throw notFound();
        }
        String memberId = links.memberId(linkId);
        long memberEpoch = access.epoch(memberId);
        // 운동과 섭취는 건강정보라 민감정보 동의까지, PT 일정은 서비스 동의만 필요하다.
        boolean health = topic != Topic.PT_NEXT_WEEK;
        OptionalLong sensitiveEpoch = health ? consent.sensitiveEpoch(memberId) : OptionalLong.empty();
        if (health ? sensitiveEpoch.isEmpty() : !consent.serviceAllowed(memberId)) throw notFound();
        return new Party(memberId, trainerEpoch, memberEpoch, sensitiveEpoch);
    }

    private CoachInsight workoutDates(String userId, String linkId, LocalDate today) {
        LocalDate from = today.withDayOfMonth(1);
        Set<LocalDate> counted = new HashSet<>();
        try {
            Map<String, LocalDate> completed = new HashMap<>();
            for (ReceivedShareView share : shares.received(userId, linkId)) {
                if (share.itemType() != ShareItemType.WORKOUT || !within(LocalDate.parse(share.date()), from, today)) {
                    continue;
                }
                ShareContent content = shares.receivedOne(userId, linkId, share.shareId()).content();
                LocalDate date = sameDate(LocalDate.parse(share.date()), content.date());
                if (completed(content)) completed.put(share.shareId(), date);
            }
            // 하나씩 읽는 사이에 끝난 공유는 이미 읽었어도 뺀다. 남아 있지만 날짜가 바뀌었으면 읽은 값이 낡은 것이다.
            for (ReceivedShareView share : shares.received(userId, linkId)) {
                LocalDate date = completed.get(share.shareId());
                if (date != null) counted.add(sameDate(date, share.date()));
            }
        } catch (RuntimeException e) {
            // 읽는 중에 끝난 공유, 꺼진 공유 기능(둘 다 ShareException), 조회 실패, 어긋난 날짜를 여기서는 구분하지 않는다. 센
            // 만큼만 답하면 일부를 전체로 보이게 하므로 답하지 않는다. 역할이나 연결이 끝난 것이면 answer 의 마지막 확인이 거절한다.
            return CoachInsight.unavailable(Topic.WORKOUT_DATES, from, today, WORKOUT_SOURCE,
                "지금은 공유 기록을 확인할 수 없어 계산하지 않았어요.");
        }
        return counted.isEmpty()
            ? CoachInsight.unavailable(Topic.WORKOUT_DATES, from, today, WORKOUT_SOURCE,
                "지금 공유 중인 이번 달 완료 운동 기록이 없어 셀 수 없어요. 운동을 하지 않았다는 뜻은 아니에요.")
            : CoachInsight.workouts(from, today, WORKOUT_SOURCE, counted);
    }

    /** 같은 공유의 날짜가 서로 다르면 어느 쪽이 맞는지 알 수 없다. 기간은 목록의 날짜로 봤으므로 내용의 날짜를 그냥 쓰지 않는다. */
    private static LocalDate sameDate(LocalDate expected, String actual) {
        if (!expected.equals(LocalDate.parse(actual))) throw new IllegalStateException("conflicting workout dates");
        return expected;
    }

    /**
     * 1회 이상 한 세트가 하나라도 있어야 완료한 운동이다. 출석·코칭은 원본 set_index 가 1 이상인지도 보지만, 공유 내용은
     * 번호를 새로 매겨 여기서는 알 수 없다. 지금 API 로는 0 이하를 저장할 수 없다.
     */
    private static boolean completed(ShareContent content) {
        return content.exercises() != null && content.exercises().stream()
            .flatMap(exercise -> exercise.sets().stream()).anyMatch(set -> set.reps() > 0);
    }

    private CoachInsight ptNextWeek(String linkId, LocalDate today) {
        LocalDate from = today.with(TemporalAdjusters.next(DayOfWeek.MONDAY));
        LocalDate to = from.plusDays(6);
        List<PtSummary> slots = null;
        try {
            PtScheduleReader reader = ptReaders.getIfUnique();
            if (reader != null) slots = reader.list(linkId, from, to);
        } catch (RuntimeException e) {
            // 아래에서 계산 불가로 답한다. 원인 메시지에는 일정이 섞일 수 있어 남기지 않는다.
        }
        // 다른 연결이나 기간 밖의 예약이 하나라도 섞였으면 나머지도 믿지 않는다.
        if (slots == null || slots.stream().anyMatch(slot -> slot == null || !linkId.equals(slot.linkId())
            || slot.status() == null || slot.date() == null || !within(slot.date(), from, to))) {
            return CoachInsight.unavailable(Topic.PT_NEXT_WEEK, from, to, PT_SOURCE,
                "PT 일정을 확인할 수 없어 계산하지 않았어요. PT 캘린더에서 직접 확인해 주세요.");
        }
        List<PtSummary> booked = slots.stream()
            .filter(slot -> slot.status() == Status.CONFIRMED || slot.status() == Status.PENDING).toList();
        int confirmed = (int) booked.stream().filter(slot -> slot.status() == Status.CONFIRMED).count();
        return CoachInsight.appointments(from, to, PT_SOURCE, booked.stream().map(PtSummary::date).toList(),
            confirmed, booked.size() - confirmed);
    }

    /**
     * 하루 전체 섭취와 총소모 추정치가 둘 다 공유된 날만 총소모에서 섭취를 뺀다. 지금은 근거를 읽는 구현이 없어 늘 계산
     * 불가다. 공유된 음식 몇 개의 합이나 목표 칼로리로 대신하지 않는다.
     *
     * <p>오늘은 아직 끝나지 않아 하루 전체일 수 없으므로 어제까지만 묻는다. 공유 조회(TrainerShareService)는 끝난 공유를
     * 정리하며 쓰므로 여기서는 부르지 않는다.
     */
    private CoachInsight energyDeficit(String userId, String linkId, Party party, LocalDate today) {
        LocalDate from = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
        LocalDate lastFullDay = today.minusDays(1);
        try {
            // 둘 이상이면 예외가 나서 "확인할 수 없음"이 된다.
            EnergyEvidenceReader reader = energyReaders.getIfAvailable();
            if (reader != null && lastFullDay.isBefore(from)) {
                return energyUnavailable(from, today, "이번 주에 아직 끝난 날이 없어 계산할 수 없어요.");
            }
            Map<LocalDate, Map<Kind, Integer>> days = reader == null ? Map.of() : wholeDays(reader,
                new Grant(linkId, userId, party.memberId(), party.trainerEpoch(), party.memberEpoch(),
                    party.sensitiveEpoch().orElseThrow()), from, lastFullDay);
            if (days.isEmpty()) {
                return energyUnavailable(from, today, "하루 전체 섭취량과 총소모 추정치가 함께 공유된 날이 없어 계산할 수 없어요."
                    + " 목표 칼로리나 일부 식단으로 추정하지 않아요.");
            }
            int deficit = 0;
            for (Map<Kind, Integer> day : days.values()) {
                deficit = Math.addExact(deficit, Math.subtractExact(
                    day.get(Kind.TOTAL_EXPENDITURE_ESTIMATE), day.get(Kind.COMPLETE_DAILY_INTAKE)));
            }
            return CoachInsight.energy(from, today, ENERGY_SOURCE, days.keySet(), deficit);
        } catch (BusinessException | AccountAccessException e) {
            // 거절을 "공유한 자료 없음"으로 바꾸지 않는다. 이유도 알리지 않는다.
            throw notFound();
        } catch (RuntimeException e) {
            // 조회 실패, 믿을 수 없는 근거, 계산 범위 초과. 원인 메시지에는 기록이 섞일 수 있어 남기지 않는다.
            return energyUnavailable(from, today, "지금은 공유된 섭취량과 총소모 추정치를 확인할 수 없어 계산하지 않았어요.");
        }
    }

    /** 섭취와 총소모가 모두 있는 날. 믿을 수 없는 근거가 하나라도 있으면 예외를 던져 나머지도 쓰지 않는다. */
    private Map<LocalDate, Map<Kind, Integer>> wholeDays(EnergyEvidenceReader reader, Grant grant, LocalDate from,
                                                         LocalDate to) {
        // 똑같은 행은 하나로 본다. 목록이나 행이 null 이면 예외가 난다.
        Set<Evidence> shared = Set.copyOf(reader.read(grant, from, to));
        // 읽는 사이 멈췄거나 바뀐 공유가 있으면 이미 읽은 값도 쓰지 않는다. 기한은 그 뒤의 시각으로 본다.
        boolean trusted = shared.equals(Set.copyOf(reader.read(grant, from, to)));
        Instant now = clock.instant();
        Map<LocalDate, Map<Kind, Integer>> days = new HashMap<>();
        for (Evidence item : shared) {
            trusted &= item.grant().equals(grant) && within(item.date(), from, to)
                && !now.isBefore(item.approvedAt()) && now.isBefore(item.expiresAt());
            // 그날이 끝나기 전에 승인한 값은 하루 전체가 아니다. 거짓은 아니므로 그 값만 뺀다.
            if (item.approvedAt().isBefore(item.date().plusDays(1).atStartOfDay(KST).toInstant())) continue;
            trusted &= item.kcal() <= MAX_DAILY_KCAL
                && (item.kind() != Kind.TOTAL_EXPENDITURE_ESTIMATE || item.kcal() >= MIN_DAILY_EXPENDITURE_KCAL);
            // 같은 날 같은 종류가 둘이면 어느 쪽이 맞는지 알 수 없다.
            trusted &= days.computeIfAbsent(item.date(), date -> new EnumMap<>(Kind.class))
                .putIfAbsent(item.kind(), item.kcal()) == null;
        }
        if (!trusted) throw new IllegalStateException("untrusted energy evidence");
        days.values().removeIf(day -> day.size() < Kind.values().length);
        return days;
    }

    private static CoachInsight energyUnavailable(LocalDate from, LocalDate today, String reason) {
        return CoachInsight.unavailable(Topic.ENERGY_DEFICIT, from, today, ENERGY_SOURCE, reason);
    }

    private static boolean within(LocalDate date, LocalDate from, LocalDate to) {
        return !date.isBefore(from) && !date.isAfter(to);
    }

    private static BusinessException notFound() {
        return new BusinessException(ErrorCode.NOT_FOUND);
    }
}
