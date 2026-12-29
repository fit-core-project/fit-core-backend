package com.fitcore.api.domain.trainer.coaching;

import lombok.RequiredArgsConstructor;

import java.util.List;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import com.fitcore.api.domain.trainer.link.TrainerLinks;

/**
 * V15 초대 수락 이력에서 이 연결로 받은 복제본만 찾는다. 식별자 두 개만 읽고 루틴 내용은 읽지 않는다.
 *
 * <p>권한 판단은 TrainerLinks.active 가 하고(역할, epoch, 트레이너 승인), 아래 조건은 그 연결에 속한 행만 고른다.
 * 결과를 저장하지 않으므로 해제·정지·삭제가 다음 호출부터 바로 반영된다.
 */
@Component
@ConditionalOnProperty(name = "fit.trainer.enabled", havingValue = "true")
@RequiredArgsConstructor
public class LinkAcceptedCopies implements AcceptedCopies {
    // 같은 트랜잭션에서는 JPA 가 먼저 읽은 연결을 다시 쓰므로, 그 뒤에 커밋된 해제와 중지는 여기의 revoked_at 과 paused_at 으로 막는다.
    // routine_finals.user_id 는 다른 컬럼과 조인하지 않고 값으로 비교한다(운영 collation 이 다를 수 있다).
    private static final String ACCEPTED = "SELECT i.copied_final_id, i.routine_final_id FROM trainer_links l"
        + " JOIN trainer_invites i ON i.link_id = l.link_id AND i.trainer_epoch = l.trainer_epoch"
        + " JOIN routine_finals c ON c.routine_final_id = i.copied_final_id"
        + " JOIN routine_finals s ON s.routine_final_id = i.routine_final_id"
        + " WHERE l.link_id = :linkId AND l.revoked_at IS NULL AND l.paused_at IS NULL"
        + " AND l.trainer_id = :trainerId AND l.member_id = :memberId"
        + " AND i.trainer_id = :trainerId AND i.member_id = :memberId"
        + " AND i.used_at IS NOT NULL AND i.revoked_at IS NULL"
        + " AND c.user_id = :memberId AND s.user_id = :trainerId"
        + " ORDER BY i.used_at, i.invite_id";

    private final TrainerLinks links;
    private final NamedParameterJdbcTemplate jdbc;

    /** 확인 도중 연결이 끊기면 TrainerLinks 가 NOT_FOUND 를 던진다. 잡지 않고 그대로 404 로 끝낸다. */
    @Override
    @Transactional(readOnly = true)
    public List<Copy> forLink(String linkId) {
        if (!links.active(linkId)) {
            return List.of();
        }
        return jdbc.query(ACCEPTED, new MapSqlParameterSource()
                .addValue("linkId", linkId)
                .addValue("trainerId", links.trainerId(linkId))
                .addValue("memberId", links.memberId(linkId)),
            (rs, i) -> new Copy(rs.getString("copied_final_id"), rs.getString("routine_final_id")));
    }
}
