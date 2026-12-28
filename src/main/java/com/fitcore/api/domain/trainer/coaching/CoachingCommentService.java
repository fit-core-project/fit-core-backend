package com.fitcore.api.domain.trainer.coaching;

import lombok.RequiredArgsConstructor;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import com.fitcore.api.domain.trainer.coaching.CoachingDtos.CommentRequest;
import com.fitcore.api.domain.trainer.coaching.CoachingDtos.CommentView;
import com.fitcore.api.domain.trainer.coaching.CoachingDtos.ThreadView;
import com.fitcore.api.domain.trainer.coaching.CoachingGate.Party;

/** 회원이 명시적으로 공유한 항목에만 남기는 코멘트와 답글. 공유 항목의 내용은 읽거나 복사하지 않는다. */
@Service
@ConditionalOnProperty(name = "fit.trainer.enabled", havingValue = "true")
@RequiredArgsConstructor
public class CoachingCommentService {
    static final int MAX_BODY = 500;
    static final int MAX_PER_SHARE = 200;
    static final int MAX_PER_MINUTE = 10;
    private static final int MAX_THREADS = 50;
    private static final String IN_THREAD = " FROM trainer_coaching_comments WHERE link_id = :linkId AND share_id = :shareId";
    private static final String COLUMNS = "SELECT comment_id, parent_id, author_role, body, created_at, deleted_at";

    private final CoachingGate gate;
    private final CoachingNoticeService notices;
    private final NamedParameterJdbcTemplate jdbc;

    @Transactional(isolation = Isolation.READ_COMMITTED, noRollbackFor = CoachingGate.ShareClosed.class)
    public List<ThreadView> threads(String linkId) {
        gate.requireParty(linkId);
        return jdbc.query("SELECT share_id, COUNT(*) AS comment_count, MAX(created_at) AS last_at"
                    + " FROM trainer_coaching_comments WHERE link_id = :linkId GROUP BY share_id ORDER BY last_at DESC",
                new MapSqlParameterSource("linkId", linkId),
                (rs, i) -> new ThreadView(rs.getString("share_id"), rs.getInt("comment_count"),
                    CoachingTime.iso(rs.getObject("last_at", LocalDateTime.class))))
            .stream()
            .filter(thread -> gate.shareActive(linkId, thread.shareId()))
            .limit(MAX_THREADS)
            .toList();
    }

    @Transactional(isolation = Isolation.READ_COMMITTED, noRollbackFor = CoachingGate.ShareClosed.class)
    public List<CommentView> list(String linkId, String shareId) {
        Party party = gate.requireShare(linkId, shareId);
        return jdbc.query(COLUMNS + IN_THREAD + " ORDER BY created_at, comment_id", params(party, shareId),
                (rs, i) -> read(rs))
            .stream().map(stored -> stored.view(party)).toList();
    }

    // READ_COMMITTED: 동시 중복 요청에서 진 쪽이 먼저 커밋된 행을 읽을 수 있어야 같은 결과를 돌려준다.
    @Transactional(isolation = Isolation.READ_COMMITTED, noRollbackFor = CoachingGate.ShareClosed.class)
    public CommentView add(String linkId, String shareId, CommentRequest request) {
        Party party = gate.lockShare(linkId, shareId);
        String body = request.body() == null ? "" : request.body().strip();
        if (body.isEmpty() || body.length() > MAX_BODY) {
            throw CoachingGate.error(HttpStatus.BAD_REQUEST);
        }
        String parentId = request.parentId() == null ? null : request.parentId().toLowerCase(Locale.ROOT);
        LocalDateTime now = CoachingTime.nowUtc();
        MapSqlParameterSource params = params(party, shareId)
            .addValue("requestId", request.requestId().toLowerCase(Locale.ROOT))
            .addValue("parentId", parentId)
            .addValue("body", body)
            .addValue("now", now)
            .addValue("since", now.minusMinutes(1));

        Optional<Stored> previous = findByRequest(params);
        if (previous.isPresent()) {
            return replay(previous.get(), parentId, body, party);
        }
        // 답글은 한 단계만. 다른 연결·다른 공유 항목의 코멘트에는 달 수 없다.
        if (parentId != null && count(IN_THREAD + " AND comment_id = :parentId AND parent_id IS NULL"
            + " AND deleted_at IS NULL", params) == 0) {
            throw CoachingGate.error(HttpStatus.NOT_FOUND);
        }
        if (count(IN_THREAD, params) >= MAX_PER_SHARE) {
            throw CoachingGate.error(HttpStatus.CONFLICT);
        }
        if (count(" FROM trainer_coaching_comments WHERE link_id = :linkId AND author_role = :role"
            + " AND created_at > :since", params) >= MAX_PER_MINUTE) {
            throw CoachingGate.error(HttpStatus.TOO_MANY_REQUESTS);
        }

        String commentId = UUID.randomUUID().toString();
        try {
            jdbc.update("INSERT INTO trainer_coaching_comments (comment_id, link_id, share_id, member_id, trainer_id,"
                + " author_role, parent_id, request_id, body, created_at) VALUES (:commentId, :linkId, :shareId,"
                + " :memberId, :trainerId, :role, :parentId, :requestId, :body, :now)",
                params.addValue("commentId", commentId));
        } catch (DuplicateKeyException e) {
            // 동시에 온 같은 요청이 먼저 저장됐다.
            Stored winner = findByRequest(params).orElseThrow(() -> CoachingGate.error(HttpStatus.CONFLICT));
            return replay(winner, parentId, body, party);
        }
        notices.add(party.otherId(), linkId, CoachingNoticeService.COMMENT, shareId);
        return new Stored(commentId, parentId, party.role().name(), body, now, false).view(party);
    }

    /**
     * 본인 코멘트만. 본문은 바로 지우고 답글이 끊기지 않게 자리만 남긴다.
     * 공유나 연결이 끝난 뒤에는 작성자에게도 404 이고 아무것도 바꾸지 않는다. 공유 종료 시 서버가 정리한다.
     */
    @Transactional(isolation = Isolation.READ_COMMITTED, noRollbackFor = CoachingGate.ShareClosed.class)
    public void delete(String linkId, String shareId, String commentId) {
        Party party = gate.lockShare(linkId, shareId);
        MapSqlParameterSource params = params(party, shareId)
            .addValue("commentId", commentId)
            .addValue("now", CoachingTime.nowUtc());
        String own = " link_id = :linkId AND share_id = :shareId AND comment_id = :commentId AND author_role = :role";
        int deleted = jdbc.update("UPDATE trainer_coaching_comments SET body = NULL, deleted_at = :now WHERE" + own
            + " AND deleted_at IS NULL", params);
        if (deleted == 0 && count(" FROM trainer_coaching_comments WHERE" + own, params) == 0) {
            throw CoachingGate.error(HttpStatus.NOT_FOUND);
        }
    }

    private CommentView replay(Stored stored, String parentId, String body, Party party) {
        if (stored.deleted() || !stored.body().equals(body) || !Objects.equals(stored.parentId(), parentId)) {
            throw CoachingGate.error(HttpStatus.CONFLICT);
        }
        return stored.view(party);
    }

    private Optional<Stored> findByRequest(MapSqlParameterSource params) {
        return jdbc.query(COLUMNS + IN_THREAD + " AND author_role = :role AND request_id = :requestId", params,
            (rs, i) -> read(rs)).stream().findFirst();
    }

    private int count(String fromWhere, MapSqlParameterSource params) {
        Integer count = jdbc.queryForObject("SELECT COUNT(*)" + fromWhere, params, Integer.class);
        return count == null ? 0 : count;
    }

    private static MapSqlParameterSource params(Party party, String shareId) {
        return new MapSqlParameterSource()
            .addValue("linkId", party.linkId())
            .addValue("shareId", shareId)
            .addValue("memberId", party.memberId())
            .addValue("trainerId", party.trainerId())
            .addValue("role", party.role().name());
    }

    private static Stored read(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new Stored(rs.getString("comment_id"), rs.getString("parent_id"), rs.getString("author_role"),
            rs.getString("body"), rs.getObject("created_at", LocalDateTime.class), rs.getObject("deleted_at") != null);
    }

    private record Stored(
        String id, String parentId, String authorRole, String body, LocalDateTime createdAt, boolean deleted
    ) {
        CommentView view(Party party) {
            return new CommentView(id, parentId, authorRole, authorRole.equals(party.role().name()),
                deleted ? null : body, deleted, CoachingTime.iso(createdAt));
        }
    }
}
