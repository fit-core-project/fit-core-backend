package com.fitcore.api.domain.trainer.care;

import lombok.RequiredArgsConstructor;

import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import com.fitcore.api.domain.trainer.account.TrainerAccess;
import com.fitcore.api.domain.trainer.care.CareApprovals.Metrics;
import com.fitcore.api.domain.trainer.care.CareApprovals.Snapshot;
import com.fitcore.api.domain.trainer.care.CareContract.CareBody;
import com.fitcore.api.domain.trainer.care.CareContract.CareDetail;
import com.fitcore.api.domain.trainer.care.CareContract.CareList;
import com.fitcore.api.domain.trainer.care.CareContract.CareMember;
import com.fitcore.api.domain.trainer.care.CareContract.CarePt;
import com.fitcore.api.domain.trainer.care.CareContract.CareTargets;
import com.fitcore.api.domain.trainer.care.CareRecords.Meal;
import com.fitcore.api.domain.trainer.care.CareRecords.Read;
import com.fitcore.api.domain.trainer.care.CareRecords.Shelf;
import com.fitcore.api.domain.trainer.care.CareRecords.Workout;
import com.fitcore.api.domain.trainer.care.CareScope.Party;
import com.fitcore.api.domain.trainer.inquiry.CoachMetricGrants;
import com.fitcore.api.domain.trainer.inquiry.CoachMetricGrants.Grant;
import com.fitcore.api.domain.trainer.membership.Membership;
import com.fitcore.api.domain.trainer.membership.MembershipService;
import com.fitcore.api.global.auth.SandboxPrincipal;
import com.fitcore.api.global.auth.jwt.JwtFilter;
import com.fitcore.api.global.common.util.SecurityUtils;
import com.fitcore.api.global.error.ErrorCode;
import com.fitcore.api.global.error.exception.BusinessException;

/**
 * 트레이너가 자기 회원의 상태를 본다. 읽기만 한다. AI 를 부르지 않고, 끝난 공유를 정리하지도 않는다.
 *
 * <p>로그인, 역할, 샌드박스, 연결, 동의를 읽기 전과 답하기 직전에 모두 확인하고, 두 번 모두 허락된 것만 내보낸다. 읽는 사이 끝난
 * 연결과 공유는 답에서 빠진다.
 * <br>트랜잭션을 열지 않는다. MariaDB 의 REPEATABLE READ 로 묶이면 뒤의 확인이 방금 커밋된 철회를 보지 못한다.
 *
 * <p>읽지 못하면 0 이나 빈 목록으로 바꾸지 않고 오류로 끝낸다.
 */
@Service
@RequiredArgsConstructor
@ConditionalOnProperty(name = "fit.trainer.enabled", havingValue = "true")
class CareService {
    private static final ZoneId KST = ZoneId.of("Asia/Seoul");
    private static final int LOW_PT = 2;
    private static final int WEEK = 7;

    private final SecurityUtils securityUtils;
    private final TrainerAccess access;
    private final MembershipService memberships;
    private final CoachMetricGrants grants;
    private final CareQueries queries;
    private final CareApprovals approvals;
    private final CareRecords records;
    private final CareLessons lessons;
    private final CareMetrics metrics;

    private Clock clock = Clock.system(KST);

    /** 지금 볼 수 있는 트레이너. 권한이 끊겼다 이어지면 세대가 달라 같지 않다. */
    private record Viewer(String trainerId, long epoch, Long ownerEpoch) {
    }

    /** 두 번의 확인을 모두 통과한 것. members 는 최근 신청부터. */
    private record Seen(List<Membership> members, Snapshot open, Map<String, Shelf> shelves, Map<String, CarePt> lessons) {
        CareMember member(Membership member, Metrics allowed, LocalDate today) {
            String linkId = member.linkId();
            return view(member, open.consents().containsKey(linkId), allowed, shelves.getOrDefault(linkId, Shelf.EMPTY),
                lessons.get(linkId), today);
        }
    }

    CareList list() {
        Viewer viewer = enter();
        LocalDateTime now = LocalDateTime.ofInstant(clock.instant(), KST);
        LocalDate today = now.toLocalDate();
        List<Membership> members = roster();
        CareScope scope = scope(viewer, members);
        Seen seen = see(scope, members, now);
        Map<String, Metrics> allowed = approvals.metrics(scope, seen.open().generations(), utc());
        leave(viewer);
        return new CareList(today.toString(), seen.members().stream()
            .map(member -> seen.member(member, allowed.getOrDefault(member.linkId(), Metrics.NONE), today)).toList());
    }

    /**
     * @param days 오늘을 포함해 며칠을 볼지
     * @throws BusinessException 볼 수 없는 연결은 이유와 관계없이 404
     */
    CareDetail detail(String linkId, int days) {
        Viewer viewer = enter();
        LocalDateTime now = LocalDateTime.ofInstant(clock.instant(), KST);
        LocalDate today = now.toLocalDate();
        LocalDate from = today.minusDays(days - 1L);
        List<Membership> selected = roster().stream().filter(member -> member.linkId().equals(linkId)).toList();
        CareScope scope = scope(viewer, selected);
        Party party = scope.parties().get(linkId);
        if (party == null) throw notFound();

        Grant before = grants.lookup(viewer.trainerId(), linkId);
        Optional<List<CareBody>> body = before.bodyTrend() ? metrics.body(party.memberId(), from, today) : Optional.empty();
        CareTargets targets = before.nutritionTargets() ? metrics.targets(party.memberId()) : null;

        Seen seen = see(scope, selected, now);
        // 저장할 때마다 revision 이 바뀌므로, 읽는 사이 껐다가 다시 켠 허락도 같지 않다.
        boolean unchanged = before.equals(grants.lookup(viewer.trainerId(), linkId));
        leave(viewer);
        if (seen.members().isEmpty()) throw notFound();

        Metrics allowed = new Metrics(unchanged && body.isPresent(), unchanged && targets != null);
        Shelf shelf = seen.shelves().getOrDefault(linkId, Shelf.EMPTY);
        return new CareDetail(today.toString(), days, seen.member(seen.members().getFirst(), allowed, today),
            new CareWorkouts(shelf.workouts()).since(from), CareMeals.since(from, shelf.meals()),
            allowed.body() ? body.orElseThrow() : List.of(), allowed.targets() ? targets : null);
    }

    // ---- 확인 ----

    private Viewer enter() {
        String trainerId = securityUtils.getCurrentUserId();
        if (JwtFilter.DEMO_USER_ID.equals(trainerId)) throw new BusinessException(ErrorCode.ACCESS_DENIED);
        // epoch 를 먼저 읽어야 그 사이의 변경이 무효 쪽으로 처리된다 (TrainerAccess).
        long epoch = access.epoch(trainerId);
        SandboxPrincipal sandbox = SandboxPrincipal.current();
        Long ownerEpoch = sandbox == null ? null : access.epoch(sandbox.getOwnerId());
        access.requireTrainer(trainerId);
        if (access.outsideOwnSandbox(trainerId)) throw new BusinessException(ErrorCode.ACCESS_DENIED);
        return new Viewer(trainerId, epoch, ownerEpoch);
    }

    /** 읽는 사이 권한이 끊겼다 이어졌으면 읽은 것을 쓰지 않는다. */
    private void leave(Viewer viewer) {
        if (!viewer.equals(enter())) throw notFound();
    }

    /** 양쪽 역할과 epoch, 샌드박스, 승인, 열린 연결, 서비스 동의가 모두 유효한 회원만. 한 번에 확인한다 (MembershipService). */
    private List<Membership> roster() {
        return memberships.members().stream().filter(member -> member.linkId() != null).toList();
    }

    /** 허락을 확인하고, 읽고, 허락과 연결을 다시 확인한다. 그 사이 새로 연결된 회원은 읽지 않았으므로 넣지 않는다. */
    private Seen see(CareScope scope, List<Membership> selected, LocalDateTime now) {
        Snapshot first = approvals.read(scope, utc());
        Read read = records.read(first.shares());
        Map<String, CarePt> pt = lessons.read(scope, now);
        Snapshot open = first.and(approvals.read(scope, utc()));
        Set<String> connected = roster().stream().map(Membership::linkId).collect(Collectors.toSet());
        List<Membership> members = selected.stream()
            .filter(member -> connected.contains(member.linkId()) && scope.parties().containsKey(member.linkId())).toList();
        return new Seen(members, open, CareRecords.shelves(read, open.shares(), now.toLocalDate()), pt);
    }

    /** 확인한 연결의 회원 ID 를 찾는다. 이 ID 는 응답에 넣지 않는다. */
    private CareScope scope(Viewer viewer, List<Membership> members) {
        return new CareScope(viewer.trainerId(), viewer.epoch(), viewer.ownerEpoch(),
            queries.in(members.stream().map(Membership::linkId).toList(), "SELECT link_id, member_id, member_epoch"
                    + " FROM trainer_links WHERE link_id IN (:ids) AND trainer_id = :trainerId",
                Map.of("trainerId", viewer.trainerId()),
                (rs, row) -> Map.entry(rs.getString("link_id"),
                    new Party(rs.getString("member_id"), rs.getLong("member_epoch"))))
                .stream().collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue)));
    }

    private LocalDateTime utc() {
        return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
    }

    private static BusinessException notFound() {
        return new BusinessException(ErrorCode.NOT_FOUND);
    }

    // ---- 회원 요약 ----

    private static CareMember view(Membership member, boolean sharing, Metrics allowed, Shelf shelf, CarePt pt,
                                   LocalDate today) {
        LocalDate week = today.minusDays(WEEK - 1L);
        List<LocalDate> workouts = shelf.workouts().stream().map(Workout::date).toList();
        List<LocalDate> meals = shelf.meals().stream().map(Meal::date).distinct().toList();
        Integer workouts7d = sharing ? since(week, workouts) : null;
        List<String> attention = new ArrayList<>();
        if (pt.remaining() != null && pt.remaining() <= LOW_PT) attention.add("LOW_PT");
        if (pt.pendingCount() > 0) attention.add("PENDING_PT");
        // 공유하지 않는 회원에게는 붙이지 않는다. 운동을 안 했다는 뜻으로 읽히면 안 된다.
        if (Objects.equals(workouts7d, 0)) attention.add("NO_SHARED_WORKOUT_7D");
        return new CareMember(member.linkId(), member.partnerAlias(), sharing, allowed.body(), allowed.targets(),
            List.copyOf(attention), latest(workouts), latest(meals), workouts7d, sharing ? since(week, meals) : null, pt);
    }

    private static int since(LocalDate from, List<LocalDate> dates) {
        return (int) dates.stream().filter(date -> !date.isBefore(from)).count();
    }

    private static String latest(List<LocalDate> dates) {
        return dates.stream().max(LocalDate::compareTo).map(LocalDate::toString).orElse(null);
    }
}
