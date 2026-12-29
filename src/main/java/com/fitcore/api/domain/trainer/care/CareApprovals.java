package com.fitcore.api.domain.trainer.care;

import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.fitcore.api.domain.trainer.care.CareScope.Party;
import com.fitcore.api.domain.trainer.privacy.ConsentPurpose;
import com.fitcore.api.domain.trainer.share.ShareItemType;
import com.fitcore.api.global.auth.jwt.JwtFilter;

/**
 * 여러 회원이 지금 허락한 것을 한 번에 읽는다. 조건은 공유 화면(ShareGate, TrainerShareService)과 코치 도우미 공유
 * (CoachMetricGrantService)와 같다. 그 둘은 연결마다 여러 번 읽거나 끝난 공유를 정리하며 쓰기도 해서 여기서 쓰지 않는다.
 *
 * <p>고지 버전은 각 패키지 밖에서 볼 수 없어 다시 적었다. 어긋나면 허락이 없는 것으로 처리되므로 더 보여 주는 일은 없다.
 * 두 쪽의 판단이 같은지는 테스트가 확인한다.
 */
@Component
class CareApprovals {
    static final String SHARE_NOTICE = "trainer-share-v2";
    static final String METRIC_NOTICE = "2026-12-29.1";

    private final CareQueries queries;
    private final boolean sharingEnabled;
    private final boolean metricsEnabled;

    CareApprovals(CareQueries queries, @Value("${fit.trainer.sharing-enabled:false}") boolean sharingEnabled,
                  @Value("${fit.trainer.help.enabled:false}") boolean helpEnabled) {
        this.queries = queries;
        this.sharingEnabled = sharingEnabled;
        this.metricsEnabled = sharingEnabled && helpEnabled;
    }

    /** 회원이 승인한 기록 하나. hash 는 승인한 미리보기의 해시. */
    record Share(String shareId, String linkId, String memberId, ShareItemType type, String itemId, String hash) {
    }

    /**
     * 한 시점의 허락.
     *
     * @param consents    기록 제공에 동의한 연결 ID 와 그 동의 ID
     * @param generations 민감정보 동의가 유효한 회원 ID 와 그 동의의 세대
     */
    record Snapshot(Map<String, String> consents, Set<Share> shares, Map<String, Long> generations) {

        /** 두 시점에 모두 유효했던 허락만. 그 사이 철회했다가 다시 동의했으면 동의 ID 가 달라 빠진다. */
        Snapshot and(Snapshot later) {
            Map<String, String> kept = new HashMap<>(consents);
            kept.entrySet().retainAll(later.consents.entrySet());
            Set<Share> open = shares.stream()
                .filter(share -> later.shares.contains(share) && kept.containsKey(share.linkId()))
                .collect(Collectors.toSet());
            return new Snapshot(kept, open, later.generations);
        }
    }

    /** 체성분과 영양 목표를 보여 주기로 했는지. */
    record Metrics(boolean body, boolean targets) {
        static final Metrics NONE = new Metrics(false, false);
    }

    /** @param now UTC */
    Snapshot read(CareScope scope, LocalDateTime now) {
        if (!sharingEnabled) return new Snapshot(Map.of(), Set.of(), Map.of());
        Map<String, Long> generations = generations(scope);
        record Consent(String id, String linkId) {
        }
        List<Consent> consents = queries.in(scope.linkIds(), "SELECT consent_id, link_id, member_id, member_epoch,"
                + " sensitive_epoch FROM trainer_share_consents WHERE active_link_id IN (:ids) AND ended_at IS NULL"
                + " AND trainer_id = :trainerId AND trainer_epoch = :trainerEpoch AND notice_version = :notice",
            Map.of("trainerId", scope.trainerId(), "trainerEpoch", scope.trainerEpoch(), "notice", SHARE_NOTICE),
            (rs, row) -> {
                String linkId = rs.getString("link_id");
                String memberId = rs.getString("member_id");
                boolean valid = scope.owns(linkId, memberId)
                    && scope.parties().get(linkId).epoch() == rs.getLong("member_epoch")
                    && Objects.equals(generations.get(memberId), rs.getLong("sensitive_epoch"));
                return valid ? new Consent(rs.getString("consent_id"), linkId) : null;
            });
        Map<String, String> links = consents.stream().collect(Collectors.toMap(Consent::id, Consent::linkId));
        List<Share> shares = queries.in(links.keySet(), "SELECT share_id, consent_id, link_id, item_type, item_id,"
                + " content_hash FROM trainer_shares WHERE consent_id IN (:ids) AND item_type IN ('WORKOUT', 'DIET')"
                + " AND ended_at IS NULL AND expires_at > :now", Map.of("now", now),
            (rs, row) -> {
                String linkId = rs.getString("link_id");
                if (!linkId.equals(links.get(rs.getString("consent_id")))) return null;
                return new Share(rs.getString("share_id"), linkId, scope.parties().get(linkId).memberId(),
                    ShareItemType.valueOf(rs.getString("item_type")), rs.getString("item_id"),
                    rs.getString("content_hash"));
            });
        return new Snapshot(consents.stream().collect(Collectors.toMap(Consent::linkId, Consent::id)),
            new HashSet<>(shares), generations);
    }

    /**
     * 연결마다 체성분과 영양 목표를 켰는지. 명단의 표시에만 쓴다. 실제 값을 내보낼 때는 CoachMetricGrants.lookup 으로 확인한다.
     *
     * @param generations 방금 읽은 {@link Snapshot#generations()}
     * @param now         UTC
     */
    Map<String, Metrics> metrics(CareScope scope, Map<String, Long> generations, LocalDateTime now) {
        if (!metricsEnabled) return Map.of();
        Map<String, Metrics> granted = new HashMap<>();
        queries.in(scope.linkIds(), "SELECT link_id, body_trend, nutrition_targets, sensitive_epoch, owner_epoch"
                + " FROM trainer_coach_metric_grants WHERE link_id IN (:ids) AND notice_version = :notice"
                + " AND expires_at > :now", Map.of("notice", METRIC_NOTICE, "now", now),
            (rs, row) -> {
                String linkId = rs.getString("link_id");
                Party party = scope.parties().get(linkId);
                boolean valid = party != null && !JwtFilter.DEMO_USER_ID.equals(party.memberId())
                    && Objects.equals(generations.get(party.memberId()), rs.getLong("sensitive_epoch"))
                    && Objects.equals(scope.ownerEpoch(), rs.getObject("owner_epoch", Long.class));
                return valid ? Map.entry(linkId,
                    new Metrics(rs.getBoolean("body_trend"), rs.getBoolean("nutrition_targets"))) : null;
            }).forEach(entry -> granted.put(entry.getKey(), entry.getValue()));
        return granted;
    }

    private Map<String, Long> generations(CareScope scope) {
        Map<String, Long> epochs = new HashMap<>();
        scope.parties().values().forEach(party -> epochs.put(party.memberId(), party.epoch()));
        Map<String, Long> generations = new HashMap<>();
        queries.in(epochs.keySet(), "SELECT user_id, access_epoch, generation FROM trainer_privacy_consents"
                + " WHERE user_id IN (:ids) AND purpose = 'SENSITIVE' AND granted = 1 AND notice_version = :version",
            Map.of("version", ConsentPurpose.SENSITIVE.version()),
            (rs, row) -> Objects.equals(epochs.get(rs.getString("user_id")), rs.getLong("access_epoch"))
                ? Map.entry(rs.getString("user_id"), rs.getLong("generation")) : null)
            .forEach(entry -> generations.put(entry.getKey(), entry.getValue()));
        return generations;
    }
}
