package com.fitcore.api.domain.trainer.coaching;

import lombok.RequiredArgsConstructor;

import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import com.fitcore.api.domain.trainer.coaching.CoachingDtos.NoticeList;
import com.fitcore.api.domain.trainer.coaching.CoachingDtos.NoticeView;

/** 인앱 알림. 종류와 대상 식별자만 저장하고, 읽을 때마다 연결과 공유가 살아 있는지 다시 확인한다. */
@Service
@ConditionalOnProperty(name = "fit.trainer.enabled", havingValue = "true")
@RequiredArgsConstructor
public class CoachingNoticeService {
    static final String COMMENT = "COMMENT";
    private static final int MAX_ITEMS = 50;

    private final CoachingGate gate;
    private final NamedParameterJdbcTemplate jdbc;

    /** 호출한 쪽 트랜잭션에 참여한다. 같은 대상의 안 읽은 알림이 있으면 새로 쌓지 않고 시각만 갱신한다. */
    @Transactional
    public void add(String recipientId, String linkId, String kind, String targetId) {
        MapSqlParameterSource params = new MapSqlParameterSource()
            .addValue("recipientId", recipientId)
            .addValue("linkId", linkId)
            .addValue("kind", kind)
            .addValue("targetId", targetId)
            .addValue("now", CoachingTime.nowUtc());
        int updated = jdbc.update("UPDATE trainer_coaching_notices SET created_at = :now"
            + " WHERE recipient_id = :recipientId AND link_id = :linkId AND kind = :kind"
            + " AND target_id = :targetId AND read_at IS NULL", params);
        if (updated == 0) {
            jdbc.update("INSERT INTO trainer_coaching_notices"
                + " (notice_id, recipient_id, link_id, kind, target_id, created_at)"
                + " VALUES (:noticeId, :recipientId, :linkId, :kind, :targetId, :now)",
                params.addValue("noticeId", UUID.randomUUID().toString()));
        }
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public NoticeList list() {
        String userId = gate.requireMemberOrTrainer();
        List<String> linkIds = gate.activeLinkIds(userId);
        if (linkIds.isEmpty()) {
            return new NoticeList(0, List.of());
        }
        Map<String, Boolean> shareActive = new HashMap<>();
        List<NoticeView> items = jdbc.query("SELECT notice_id, link_id, kind, target_id, created_at, read_at"
                    + " FROM trainer_coaching_notices WHERE recipient_id = :userId AND link_id IN (:linkIds)"
                    + " ORDER BY created_at DESC, notice_id LIMIT " + MAX_ITEMS,
                new MapSqlParameterSource().addValue("userId", userId).addValue("linkIds", linkIds),
                (rs, i) -> new NoticeView(
                    rs.getString("notice_id"), rs.getString("link_id"), rs.getString("kind"), rs.getString("target_id"),
                    CoachingTime.iso(rs.getObject("created_at", LocalDateTime.class)), rs.getObject("read_at") != null))
            .stream()
            .filter(notice -> !COMMENT.equals(notice.kind()) || shareActive.computeIfAbsent(
                notice.linkId() + ':' + notice.targetId(),
                key -> gate.shareActive(notice.linkId(), notice.targetId())))
            .toList();
        return new NoticeList((int) items.stream().filter(notice -> !notice.read()).count(), items);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED, noRollbackFor = CoachingGate.ShareClosed.class)
    public void markRead(String noticeId) {
        String userId = gate.requireMemberOrTrainer();
        record Target(String linkId, String kind, String targetId) {
        }
        MapSqlParameterSource params = new MapSqlParameterSource()
            .addValue("noticeId", noticeId)
            .addValue("userId", userId)
            .addValue("now", CoachingTime.nowUtc());
        Target target = jdbc.query("SELECT link_id, kind, target_id FROM trainer_coaching_notices"
                    + " WHERE notice_id = :noticeId AND recipient_id = :userId", params,
                (rs, i) -> new Target(rs.getString("link_id"), rs.getString("kind"), rs.getString("target_id")))
            .stream().findFirst().orElseThrow(() -> CoachingGate.error(HttpStatus.NOT_FOUND));
        if (COMMENT.equals(target.kind())) {
            gate.requireShare(target.linkId(), target.targetId());
        } else {
            gate.requireParty(target.linkId());
        }
        jdbc.update("UPDATE trainer_coaching_notices SET read_at = :now"
            + " WHERE notice_id = :noticeId AND recipient_id = :userId AND read_at IS NULL", params);
    }
}
