package com.fitcore.api.domain.trainer.challenge;

import lombok.RequiredArgsConstructor;

import java.time.Clock;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.fitcore.api.domain.trainer.challenge.ChallengeBoardResponse.Delta;
import com.fitcore.api.domain.trainer.challenge.ChallengeBoardResponse.DeltaEntry;
import com.fitcore.api.domain.trainer.challenge.ChallengeBoardResponse.DeltaStatus;
import com.fitcore.api.domain.trainer.challenge.ChallengeBoardResponse.Entry;
import com.fitcore.api.domain.trainer.challenge.ChallengeBoardResponse.Me;
import com.fitcore.api.domain.trainer.challenge.ChallengeBoardResponse.Status;
import com.fitcore.api.domain.trainer.challenge.ChallengeConsentEvent.Action;
import com.fitcore.api.domain.trainer.challenge.ChallengeConsentEvent.Item;
import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.domain.user.enums.UserStatus;
import com.fitcore.api.domain.user.repository.UserRepository;

/**
 * 같은 승인 트레이너의 활성 회원끼리 보는 주간 챌린지.
 *
 * <p>조회할 때마다 역할, 연결, epoch, 계정 상태, 동의 버전을 다시 확인한다. 하나라도 맞지 않는 참가자는
 * 행이 남아 있어도 보이지 않는다. 순위와 변화량은 저장하지 않으므로 운동 기록이나 측정값을 지우면 바로 빠진다.
 */
@Service
@ConditionalOnProperty(name = "fit.trainer.enabled", havingValue = "true")
@RequiredArgsConstructor
public class ChallengeService {
    /** FE app/challenge/challengeModel.ts 의 고지 문구 버전과 같아야 한다. */
    public static final String JOIN_NOTICE_VERSION = "challenge-join-2026-12-28";
    public static final String DELTA_NOTICE_VERSION = "challenge-delta-2026-12-28";

    /** 개인정보 하한선이라 설정으로 낮출 수 없게 상수로 둔다. */
    static final int MIN_BOARD_MEMBERS = 3;
    static final int MIN_DELTA_MEMBERS = 5;
    static final int REPORTS_TO_HIDE = 2;

    private static final ZoneId KST = ZoneId.of("Asia/Seoul");
    private static final String HIDDEN_ALIAS = "가려진 참가자";

    private final ObjectProvider<ChallengeSources> sourcesProvider;
    private final ChallengeParticipationRepository participations;
    private final ChallengeReportRepository reports;
    private final ChallengeConsentEventRepository consentEvents;
    private final UserRepository users;

    /** 민감정보 제공 근거를 확인하기 전에는 켜지 않는다. fit.trainer.enabled 와 별도다. */
    @Value("${fit.trainer.challenge.delta-enabled:false}")
    private boolean deltaEnabled;

    private Clock clock = Clock.system(KST);

    private record Group(String linkId, String trainerId, String userId, long memberEpoch, long trainerEpoch) {
    }

    private record Score(ChallengeParticipation row, int days, int goal) {
        int percent() {
            return Math.round(days * 100f / goal);
        }

        /** 반올림한 퍼센트가 아니라 분수 그대로 비교한다. 높은 달성률이 먼저. */
        static int byRate(Score a, Score b) {
            return Integer.compare(b.days * a.goal, a.days * b.goal);
        }
    }

    // ---------------------------------------------------------------- 조회

    @Transactional(readOnly = true)
    public ChallengeBoardResponse board(String userId, String linkId) {
        ChallengeSources sources = sources();
        Group group = enter(sources, userId, linkId);
        LocalDate today = LocalDate.now(clock);
        LocalDate weekStart = weekStart(today);

        ChallengeParticipation mine = findMine(sources, group).orElse(null);
        if (mine == null) {
            return new ChallengeBoardResponse(weekStart, weekStart.plusDays(6), today,
                Status.NOT_JOINED, MIN_BOARD_MEMBERS, null, List.of(), null);
        }

        // 나만 보기인 참가자는 자기 기록만 본다. 다른 참가자의 행은 읽지 않는다.
        List<ChallengeParticipation> visible = mine.isPublic()
            ? current(sources, group.trainerEpoch(), participations.findByTrainerId(group.trainerId())).stream()
                .filter(ChallengeParticipation::isPublic).toList()
            : List.of();
        Set<String> hiddenIds = hiddenIds(visible, userId);

        List<Entry> entries = rank(sources, visible, hiddenIds, userId, weekStart, today);
        Status status = !mine.isPublic() ? Status.PRIVATE
            : entries.size() < MIN_BOARD_MEMBERS ? Status.SUPPRESSED : Status.OPEN;

        return new ChallengeBoardResponse(weekStart, weekStart.plusDays(6), today, status, MIN_BOARD_MEMBERS,
            me(sources, mine, weekStart, today),
            status == Status.OPEN ? entries : List.of(),
            delta(sources, mine, visible, hiddenIds, today));
    }

    private Me me(ChallengeSources sources, ChallengeParticipation mine, LocalDate weekStart, LocalDate today) {
        int days = completedDays(sources, mine.getUserId(), weekStart, today);
        Integer goal = mine.goalFor(weekStart);
        Integer percent = goal == null ? null : new Score(mine, Math.min(days, goal), goal).percent();
        return new Me(mine.getAlias(), mine.getColor(), mine.getAvatar(), mine.getIntro(), mine.getVisibility(),
            goal, mine.goalFor(weekStart.plusWeeks(1)), days, percent,
            isHiddenForAll(mine, reports.findByParticipationIdIn(List.of(mine.getId()))));
    }

    private List<Entry> rank(ChallengeSources sources, List<ChallengeParticipation> visible, Set<String> hiddenIds,
                             String viewerId, LocalDate weekStart, LocalDate today) {
        List<Score> scores = new ArrayList<>();
        for (ChallengeParticipation row : visible) {
            Integer goal = row.goalFor(weekStart);
            if (goal != null) {
                int days = completedDays(sources, row.getUserId(), weekStart, today);
                scores.add(new Score(row, Math.min(days, goal), goal));
            }
        }
        Comparator<Score> byRate = Score::byRate;
        scores.sort(byRate.thenComparing(score -> score.row().getAliasKey()));

        List<Entry> entries = new ArrayList<>();
        int rank = 0;
        for (int i = 0; i < scores.size(); i++) {
            Score score = scores.get(i);
            if (i == 0 || Score.byRate(scores.get(i - 1), score) != 0) {
                rank = i + 1;
            }
            ChallengeParticipation row = score.row();
            boolean hidden = hiddenIds.contains(row.getId());
            entries.add(new Entry(row.getId(), score.days() == 0 ? null : rank,
                hidden ? HIDDEN_ALIAS : row.getAlias(), row.getColor(), row.getAvatar(),
                hidden ? null : row.getIntro(), score.percent(), row.getUserId().equals(viewerId), hidden));
        }
        return entries;
    }

    private Delta delta(ChallengeSources sources, ChallengeParticipation mine, List<ChallengeParticipation> visible,
                        Set<String> hiddenIds, LocalDate today) {
        if (!deltaEnabled) {
            return new Delta(DeltaStatus.OFF, MIN_DELTA_MEMBERS, null, null, null, List.of());
        }
        ScoreDelta own = scoreDelta(sources, mine.getUserId(), today).orElse(null);
        DeltaStatus status = own == null ? DeltaStatus.NO_DATA : DeltaStatus.NOT_SHARED;
        List<DeltaEntry> entries = new ArrayList<>();
        if (mine.sharesDelta(DELTA_NOTICE_VERSION)) {
            // 크기 순으로 늘어놓으면 체중 감량 경쟁이 되므로 별칭 순으로만 보여 준다.
            visible.stream()
                .filter(row -> row.sharesDelta(DELTA_NOTICE_VERSION))
                .sorted(Comparator.comparing(ChallengeParticipation::getAliasKey))
                .forEach(row -> scoreDelta(sources, row.getUserId(), today).ifPresent(value ->
                    entries.add(new DeltaEntry(hiddenIds.contains(row.getId()) ? HIDDEN_ALIAS : row.getAlias(),
                        row.getColor(), row.getAvatar(), value.value(), row.getId().equals(mine.getId())))));
            status = entries.size() < MIN_DELTA_MEMBERS ? DeltaStatus.SUPPRESSED : DeltaStatus.OPEN;
        }
        return new Delta(status, MIN_DELTA_MEMBERS,
            own == null ? null : own.value(), own == null ? null : own.from(), own == null ? null : own.to(),
            status == DeltaStatus.OPEN ? entries : List.of());
    }

    // ---------------------------------------------------------------- 참가와 철회

    @Transactional
    public void join(String userId, String linkId, ChallengeRequests.Join request) {
        ChallengeSources sources = sources();
        Group group = enter(sources, userId, linkId);
        requireNotice(JOIN_NOTICE_VERSION, request.noticeVersion());
        ChallengeText.Alias alias = ChallengeText.alias(request.alias());
        String intro = ChallengeText.intro(request.intro());
        rejectRealName(userId, alias, intro);

        LocalDate nextWeek = weekStart(LocalDate.now(clock)).plusWeeks(1);
        try {
            removeStale(sources, group);
            if (participations.findByTrainerIdAndUserId(group.trainerId(), userId).isPresent()) {
                throw ChallengeException.conflict("CHALLENGE_ALREADY_JOINED", "이미 참가한 챌린지입니다.");
            }
            requireFreeAlias(group, alias);
            participations.saveAndFlush(ChallengeParticipation.builder()
                .trainerId(group.trainerId())
                .userId(userId)
                .linkId(linkId)
                .memberEpoch(group.memberEpoch())
                .trainerEpoch(group.trainerEpoch())
                .alias(alias.value())
                .aliasKey(alias.key())
                .color(request.color())
                .avatar(request.avatar())
                .intro(intro)
                .visibility(request.visibility())
                .goalDays(request.weeklyGoal())
                .goalFrom(nextWeek)
                .profileVersion(1)
                .joinNoticeVersion(JOIN_NOTICE_VERSION)
                .joinedAt(utcNow())
                .build());
        } catch (DataIntegrityViolationException | ConcurrencyFailureException e) {
            throw concurrentChange();
        }
        logConsent(userId, linkId, Item.JOIN, Action.GRANTED, JOIN_NOTICE_VERSION);
    }

    @Transactional
    public void update(String userId, String linkId, ChallengeRequests.Profile request) {
        ChallengeSources sources = sources();
        Group group = enter(sources, userId, linkId);
        ChallengeText.Alias alias = ChallengeText.alias(request.alias());
        String intro = ChallengeText.intro(request.intro());
        rejectRealName(userId, alias, intro);

        try {
            ChallengeParticipation mine = lockMine(sources, group);
            if (!alias.key().equals(mine.getAliasKey())) {
                removeStale(sources, group);
                requireFreeAlias(group, alias);
            }
            mine.changeProfile(alias, intro, request.color(), request.avatar(), request.visibility());
            mine.changeGoal(request.weeklyGoal(), weekStart(LocalDate.now(clock)));
            if (!mine.isPublic()) {
                // 다시 공개로 바꿔도 예전 변화량 동의가 살아나지 않게 한다.
                withdrawDelta(mine);
            }
            participations.saveAndFlush(mine);
        } catch (DataIntegrityViolationException | ConcurrencyFailureException e) {
            throw concurrentChange();
        }
    }

    /** 연결이 이미 끊겼거나 정지 뒤 복구된 경우에도 본인 행은 지울 수 있어야 하므로 enter() 를 거치지 않는다. */
    @Transactional
    public void leave(String userId, String linkId) {
        participations.findForUpdateByLinkIdAndUserId(linkId, userId).ifPresent(mine -> {
            withdrawDelta(mine);
            logConsent(userId, linkId, Item.JOIN, Action.WITHDRAWN, mine.getJoinNoticeVersion());
            participations.delete(mine);
        });
    }

    @Transactional
    public void shareDelta(String userId, String linkId, ChallengeRequests.Consent request) {
        if (!deltaEnabled) {
            throw ChallengeException.forbidden("CHALLENGE_DELTA_DISABLED", "변화량 공유를 아직 사용할 수 없습니다.");
        }
        ChallengeSources sources = sources();
        Group group = enter(sources, userId, linkId);
        requireNotice(DELTA_NOTICE_VERSION, request.noticeVersion());
        ChallengeParticipation mine = lockMine(sources, group);
        if (!mine.isPublic()) {
            throw ChallengeException.conflict("CHALLENGE_PRIVATE", "나만 보기 상태에서는 변화량을 공유할 수 없습니다.");
        }
        // 본인 변화량을 확인하지 못한 상태에서 받은 동의는 유효한 동의로 보지 않는다.
        if (scoreDelta(sources, userId, LocalDate.now(clock)).isEmpty()) {
            throw ChallengeException.conflict("CHALLENGE_DELTA_NOT_READY", "비교할 수 있는 측정이 두 번 필요합니다.");
        }
        if (!mine.sharesDelta(DELTA_NOTICE_VERSION)) {
            mine.shareDelta(DELTA_NOTICE_VERSION, utcNow());
            logConsent(userId, linkId, Item.DELTA, Action.GRANTED, DELTA_NOTICE_VERSION);
        }
    }

    @Transactional
    public void stopDelta(String userId, String linkId) {
        participations.findForUpdateByLinkIdAndUserId(linkId, userId).ifPresent(this::withdrawDelta);
    }

    @Transactional
    public void report(String userId, String linkId, String entryId) {
        ChallengeSources sources = sources();
        Group group = enter(sources, userId, linkId);
        findMine(sources, group).filter(ChallengeParticipation::isPublic).orElseThrow(ChallengeException::notFound);
        ChallengeParticipation target = participations.findById(entryId)
            .filter(row -> row.getTrainerId().equals(group.trainerId()) && !row.getUserId().equals(userId))
            .filter(ChallengeParticipation::isPublic)
            .filter(row -> !current(sources, group.trainerEpoch(), List.of(row)).isEmpty())
            .orElseThrow(ChallengeException::notFound);
        ChallengeReport report = reports.findByParticipationIdAndReporterUserId(target.getId(), userId)
            .orElseGet(() -> new ChallengeReport(target.getId(), userId));
        report.coverVersion(target.getProfileVersion());
        try {
            reports.saveAndFlush(report);
        } catch (DataIntegrityViolationException | ConcurrencyFailureException e) {
            throw concurrentChange();
        }
    }

    /**
     * 연결이 끊기거나 정지된 참가자의 행을 매일 지운다. 연결이 끊긴 회원은 화면에서 참가를 취소할 수 없으므로
     * 별칭과 소개가 계속 남지 않게 한다. 조회에서는 이미 바로 빠져 있다.
     */
    @Scheduled(cron = "0 10 4 * * *", zone = "Asia/Seoul")
    @Transactional
    public void removeInactive() {
        ChallengeSources sources = sourcesProvider.getIfAvailable();
        if (sources == null) {
            return;
        }
        participations.findAll().stream()
            .collect(Collectors.groupingBy(ChallengeParticipation::getTrainerId))
            .forEach((trainerId, rows) -> {
                boolean open = sources.activeTrainer(trainerId) && !activeAccounts(List.of(trainerId)).isEmpty();
                List<ChallengeParticipation> current = open
                    ? current(sources, sources.epoch(trainerId), rows) : List.of();
                expire(rows.stream().filter(row -> !current.contains(row)).toList());
            });
    }

    // ---------------------------------------------------------------- 권한

    private ChallengeSources sources() {
        ChallengeSources sources = sourcesProvider.getIfAvailable();
        if (sources == null) {
            throw ChallengeException.unavailable();
        }
        return sources;
    }

    private Group enter(ChallengeSources sources, String userId, String linkId) {
        sources.requireMember(userId);
        if (!sources.activeMember(userId) || activeAccounts(List.of(userId)).isEmpty()) {
            throw ChallengeException.forbidden("CHALLENGE_MEMBER_ONLY", "회원만 사용할 수 있습니다.");
        }
        if (!sources.activeLink(linkId) || !userId.equals(sources.memberId(linkId))) {
            throw ChallengeException.notFound();
        }
        String trainerId = sources.trainerId(linkId);
        if (trainerId == null || trainerId.equals(userId) || !sources.activeTrainer(trainerId)
            || activeAccounts(List.of(trainerId)).isEmpty()) {
            throw ChallengeException.notFound();
        }
        return new Group(linkId, trainerId, userId, sources.epoch(userId), sources.epoch(trainerId));
    }

    private Optional<ChallengeParticipation> findMine(ChallengeSources sources, Group group) {
        return onlyMine(sources, group, participations.findByTrainerIdAndUserId(group.trainerId(), group.userId()));
    }

    private ChallengeParticipation lockMine(ChallengeSources sources, Group group) {
        return onlyMine(sources, group,
            participations.findForUpdateByTrainerIdAndUserId(group.trainerId(), group.userId()))
            .orElseThrow(ChallengeException::notFound);
    }

    private Optional<ChallengeParticipation> onlyMine(ChallengeSources sources, Group group,
                                                      Optional<ChallengeParticipation> row) {
        return row.filter(mine -> mine.getLinkId().equals(group.linkId()))
            .filter(mine -> !current(sources, group.trainerEpoch(), List.of(mine)).isEmpty());
    }

    /** 지금도 이 그룹에 보일 자격이 있는 참가자만 남긴다. */
    private List<ChallengeParticipation> current(ChallengeSources sources, long trainerEpoch,
                                                 List<ChallengeParticipation> rows) {
        Set<String> accounts = activeAccounts(rows.stream().map(ChallengeParticipation::getUserId).toList());
        return rows.stream().filter(row -> JOIN_NOTICE_VERSION.equals(row.getJoinNoticeVersion())
            && row.getTrainerEpoch() == trainerEpoch
            && accounts.contains(row.getUserId())
            && sources.activeLink(row.getLinkId())
            && row.getUserId().equals(sources.memberId(row.getLinkId()))
            && row.getTrainerId().equals(sources.trainerId(row.getLinkId()))
            && sources.activeMember(row.getUserId())
            && row.getMemberEpoch() == sources.epoch(row.getUserId())).toList();
    }

    private Set<String> activeAccounts(List<String> userIds) {
        return userIds.isEmpty() ? Set.of()
            : Set.copyOf(participations.findAccountIds(userIds, UserStatus.ACTIVE));
    }

    /** 자격을 잃은 행을 지워 별칭을 돌려주고, 끊긴 연결로 남은 본인 행을 정리한다. */
    private void removeStale(ChallengeSources sources, Group group) {
        List<ChallengeParticipation> rows = participations.findByTrainerId(group.trainerId());
        List<ChallengeParticipation> current = current(sources, group.trainerEpoch(), rows);
        expire(rows.stream()
            .filter(row -> !current.contains(row)
                || row.getUserId().equals(group.userId()) && !row.getLinkId().equals(group.linkId()))
            .toList());
    }

    private void expire(List<ChallengeParticipation> stale) {
        if (stale.isEmpty()) {
            return;
        }
        stale.forEach(row -> logConsent(row.getUserId(), row.getLinkId(), Item.JOIN, Action.EXPIRED,
            row.getJoinNoticeVersion()));
        // 즉시 DELETE 한다. delete() 는 flush 때 INSERT 뒤에 실행되어 UNIQUE 에 걸린다.
        participations.deleteAllInBatch(stale);
    }

    // ---------------------------------------------------------------- 보조

    private int completedDays(ChallengeSources sources, String userId, LocalDate weekStart, LocalDate today) {
        return (int) sources.completedWorkoutDates(userId, weekStart, today).stream()
            .filter(date -> !date.isBefore(weekStart) && !date.isAfter(today))
            .distinct()
            .count();
    }

    private Optional<ScoreDelta> scoreDelta(ChallengeSources sources, String userId, LocalDate today) {
        return ScoreDelta.fourWeeks(sources.inBodyScores(userId), today);
    }

    private Set<String> hiddenIds(List<ChallengeParticipation> rows, String viewerId) {
        if (rows.isEmpty()) {
            return Set.of();
        }
        Map<String, List<ChallengeReport>> byRow = reports
            .findByParticipationIdIn(rows.stream().map(ChallengeParticipation::getId).toList()).stream()
            .collect(Collectors.groupingBy(ChallengeReport::getParticipationId));
        return rows.stream()
            .filter(row -> !row.getUserId().equals(viewerId))
            .filter(row -> {
                List<ChallengeReport> received = byRow.getOrDefault(row.getId(), List.of());
                return isHiddenForAll(row, received)
                    || received.stream().anyMatch(report -> report.getReporterUserId().equals(viewerId));
            })
            .map(ChallengeParticipation::getId)
            .collect(Collectors.toSet());
    }

    private boolean isHiddenForAll(ChallengeParticipation row, List<ChallengeReport> received) {
        return received.stream().filter(report -> report.getProfileVersion() == row.getProfileVersion())
            .count() >= REPORTS_TO_HIDE;
    }

    private void requireNotice(String current, String shown) {
        if (!current.equals(shown)) {
            throw ChallengeException.conflict("CHALLENGE_NOTICE_CHANGED", "안내 내용이 바뀌었습니다. 새로고침 후 다시 확인해 주세요.");
        }
    }

    private void requireFreeAlias(Group group, ChallengeText.Alias alias) {
        if (participations.findByTrainerId(group.trainerId()).stream()
            .anyMatch(row -> !row.getUserId().equals(group.userId()) && row.getAliasKey().equals(alias.key()))) {
            throw ChallengeException.conflict("CHALLENGE_ALIAS_TAKEN", "이 그룹에서 이미 쓰는 별칭입니다.");
        }
    }

    private void rejectRealName(String userId, ChallengeText.Alias alias, String intro) {
        String name = users.findById(userId).map(UserProfileEntity::getName).orElse(null);
        if (ChallengeText.revealsName(alias.value(), name) || ChallengeText.revealsName(intro, name)) {
            throw ChallengeException.badRequest("CHALLENGE_REAL_NAME", "별칭과 소개에 본명을 넣을 수 없습니다.");
        }
    }

    private void withdrawDelta(ChallengeParticipation mine) {
        if (mine.getDeltaNoticeVersion() != null) {
            logConsent(mine.getUserId(), mine.getLinkId(), Item.DELTA, Action.WITHDRAWN, mine.getDeltaNoticeVersion());
            mine.stopDelta();
        }
    }

    private void logConsent(String userId, String linkId, Item item, Action action, String noticeVersion) {
        consentEvents.save(new ChallengeConsentEvent(userId, linkId, item, action, noticeVersion, utcNow()));
    }

    private static ChallengeException concurrentChange() {
        return ChallengeException.conflict("CHALLENGE_CONFLICT", "다른 변경과 겹쳤습니다. 다시 시도해 주세요.");
    }

    private static LocalDate weekStart(LocalDate date) {
        return date.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
    }

    private LocalDateTime utcNow() {
        return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
    }
}
