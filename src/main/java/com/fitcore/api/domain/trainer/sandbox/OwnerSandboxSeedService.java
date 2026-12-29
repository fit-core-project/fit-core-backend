package com.fitcore.api.domain.trainer.sandbox;

import lombok.extern.slf4j.Slf4j;

import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import com.fitcore.api.domain.trainer.account.AccountRole;
import com.fitcore.api.domain.trainer.link.TrainerLinks;
import com.fitcore.api.domain.trainer.privacy.ConsentPurpose;
import com.fitcore.api.domain.trainer.privacy.PrivacyConsentService;
import com.fitcore.api.domain.trainer.sandbox.OwnerSandboxSeedStore.Account;
import com.fitcore.api.domain.trainer.sandbox.OwnerSandboxSeedStore.Link;
import com.fitcore.api.domain.trainer.sandbox.OwnerSandboxSeedStore.Marker;
import com.fitcore.api.domain.trainer.sessions.PtSessionLocks;
import com.fitcore.api.domain.trainer.share.ShareContract.ConsentRequest;
import com.fitcore.api.domain.trainer.share.TrainerShareService;
import com.fitcore.api.domain.user.enums.UserStatus;

/**
 * 소유자가 직접 누를 때만 자기 샌드박스의 회원 열 명에게 코치 화면용 가상 자료를 넣는다.
 *
 * <p>대상은 언제나 로그인한 소유자의 합성 계정이다. 요청으로 계정을 고를 수 없다. 처음 상태와 조금이라도 다르면 무엇도
 * 바꾸지 않고 거부하고, 한 번 넣은 뒤에는 표시(V37)만 보고 끝내므로 그 뒤에 고친 기록을 건드리지 않는다.
 *
 * <p>모두 한 트랜잭션이다. 소유자 행을 먼저 잠가 만들기, 초기화, 다른 넣기 요청과 한 줄로 세운다.
 */
@Slf4j
@Service
public class OwnerSandboxSeedService {
    static final String VERSION = "coach-1";
    static final int MEMBERS = 10;
    private static final String TRAINER = "TRAINER";
    private static final String MEMBER_PREFIX = "MEMBER_";
    private static final ZoneId KST = ZoneId.of("Asia/Seoul");

    private final OwnerSandboxService sandbox;
    private final OwnerSandboxStore owners;
    private final OwnerSandboxSeedStore store;
    private final TrainerLinks links;
    private final PrivacyConsentService consents;
    private final TrainerShareService shares;
    private final CoachPtFixture pt;
    private final CoachWorkoutFixture workouts;
    private final CoachNutritionFixture nutrition;
    private final boolean sharingEnabled;
    private Clock clock = Clock.system(KST);

    OwnerSandboxSeedService(OwnerSandboxService sandbox, OwnerSandboxStore owners, OwnerSandboxSeedStore store,
                            TrainerLinks links, PrivacyConsentService consents, TrainerShareService shares,
                            CoachPtFixture pt, CoachWorkoutFixture workouts, CoachNutritionFixture nutrition,
                            @Value("${fit.trainer.sharing-enabled:false}") boolean sharingEnabled) {
        this.sandbox = sandbox;
        this.owners = owners;
        this.store = store;
        this.links = links;
        this.consents = consents;
        this.shares = shares;
        this.pt = pt;
        this.workouts = workouts;
        this.nutrition = nutrition;
        this.sharingEnabled = sharingEnabled;
    }

    public enum Outcome { CREATED, EXISTS }

    /** 계정과 연결의 ID 는 담지 않는다. baseDate 는 자료를 넣은 날(KST)이고 다시 불러도 바뀌지 않는다. */
    public record Seeded(Outcome status, int members, LocalDate baseDate, String version) {
        private static Seeded of(Outcome status, Marker marker) {
            return new Seeded(status, MEMBERS, marker.baseDate(), marker.version());
        }
    }

    /** READ_COMMITTED: 잠금을 기다린 뒤의 확인이 방금 커밋된 변경을 봐야 한다. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Seeded seed(Authentication login) {
        String ownerId = sandbox.requireOwner(login);
        return PtSessionLocks.acquire(() -> {
            owners.lockOwner(ownerId);
            List<Account> accounts = store.lockAccounts(ownerId);
            // 잠금을 기다리는 동안 소유자가 아니게 됐을 수 있다.
            sandbox.requireOwner(login);
            return seedLocked(ownerId, accounts);
        });
    }

    private Seeded seedLocked(String ownerId, List<Account> accounts) {
        Map<String, Account> personas = requirePersonas(accounts);
        String trainerId = personas.get(TRAINER).userId();
        Optional<Marker> marker = store.marker(trainerId);
        if (marker.isPresent()) {
            if (!VERSION.equals(marker.get().version())) {
                throw refused("fixture_version");
            }
            return Seeded.of(Outcome.EXISTS, marker.get());
        }

        CoachFixture data = requireUntouched(ownerId, trainerId, personas);
        data.members().stream().filter(CoachFixture.Member::shared).forEach(this::share);
        seedPt(data);
        workouts.seed(data);
        nutrition.seed(data);

        Marker created = new Marker(VERSION, data.baseDate());
        store.mark(trainerId, created, LocalDateTime.now(clock.withZone(ZoneOffset.UTC)).truncatedTo(ChronoUnit.SECONDS));
        log.info("event=owner_sandbox_seeded version={}", VERSION);
        return Seeded.of(Outcome.CREATED, created);
    }

    /** 기준일을 정한 뒤 KST 자정을 넘기면 PT 자료가 거절한다. 모두 되돌아가고 다시 하면 되므로 서버 오류로 알리지 않는다. */
    private void seedPt(CoachFixture data) {
        try {
            pt.seed(data);
        } catch (IllegalStateException e) {
            if (LocalDate.now(clock).equals(data.baseDate())) {
                throw e;
            }
            throw SandboxException.busy();
        }
    }

    /** 트레이너 하나와 회원 열 명이 빠짐도 남음도 없이 있고 모두 쓸 수 있는 계정이어야 한다. */
    private static Map<String, Account> requirePersonas(List<Account> accounts) {
        Map<String, Account> personas = accounts.stream()
            .collect(Collectors.toMap(Account::persona, Function.identity()));
        if (personas.size() != MEMBERS + 1 || !personas.containsKey(TRAINER)) {
            throw SandboxException.notReady();
        }
        for (int number = 1; number <= MEMBERS; number++) {
            if (!personas.containsKey(MEMBER_PREFIX + number)) {
                throw SandboxException.notReady();
            }
        }
        for (Account account : accounts) {
            AccountRole role = TRAINER.equals(account.persona()) ? AccountRole.TRAINER : AccountRole.MEMBER;
            if (account.deleted() || !UserStatus.ACTIVE.name().equals(account.status())
                || !role.name().equals(account.role())) {
                throw refused("account");
            }
        }
        return personas;
    }

    /** 회원마다 이 트레이너와 승인된 연결이 하나씩 있고, 넣으려는 종류의 기록은 아직 하나도 없어야 한다. */
    private CoachFixture requireUntouched(String ownerId, String trainerId, Map<String, Account> personas) {
        if (!sharingEnabled) {
            throw refused("sharing_disabled");
        }
        if (!store.lockCapacity(trainerId)) {
            throw refused("capacity");
        }
        List<Link> open = store.openLinks(trainerId);
        // 같은 쌍의 열린 연결은 DB 제약으로 하나뿐이다.
        Map<String, String> linkIds = open.stream().collect(Collectors.toMap(Link::memberId, Link::linkId));
        List<CoachFixture.Member> members = new ArrayList<>();
        for (int number = 1; number <= MEMBERS; number++) {
            Account member = personas.get(MEMBER_PREFIX + number);
            String linkId = linkIds.get(member.userId());
            if (linkId == null || !links.active(linkId)) {
                throw refused("link");
            }
            if (member.bodyRecorded()) {
                throw refused("body");
            }
            members.add(new CoachFixture.Member(number, member.userId(), linkId));
        }
        if (open.size() != MEMBERS) {
            throw refused("link");
        }
        store.conflict(personas.values().stream().map(Account::userId).toList(),
                members.stream().map(CoachFixture.Member::userId).toList(), linkIds.values())
            .ifPresent(table -> {
                throw refused(table);
            });
        return new CoachFixture(ownerId, trainerId, LocalDate.now(clock), members);
    }

    /** 회원이 화면에서 하는 것과 같은 동의 두 가지. 어떤 기록을 보여 줄지는 항목마다 따로 승인해야 한다. */
    private void share(CoachFixture.Member member) {
        consents.grant(member.userId(), ConsentPurpose.SENSITIVE, ConsentPurpose.SENSITIVE.version());
        String notice = shares.consent(member.userId(), member.linkId()).noticeVersion();
        if (!shares.grant(member.userId(), member.linkId(), new ConsentRequest(notice, true)).granted()) {
            throw refused("share");
        }
    }

    /** 이유는 표나 확인 단계의 이름만 남긴다. ID 와 기록 내용은 남기지 않는다. */
    private static SandboxException refused(String reason) {
        log.warn("event=owner_sandbox_seed_refused reason={}", reason);
        return SandboxException.seedConflict();
    }
}
