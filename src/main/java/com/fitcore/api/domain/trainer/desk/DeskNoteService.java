package com.fitcore.api.domain.trainer.desk;

import lombok.RequiredArgsConstructor;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import com.fitcore.api.domain.trainer.desk.DeskDtos.NoteChange;
import com.fitcore.api.domain.trainer.desk.DeskDtos.NoteList;
import com.fitcore.api.domain.trainer.desk.DeskDtos.NoteRequest;
import com.fitcore.api.domain.trainer.desk.DeskDtos.NoteView;
import com.fitcore.api.domain.trainer.desk.DeskException.Reason;
import com.fitcore.api.domain.trainer.desk.DeskGate.Role;

/**
 * 연결마다 트레이너만 보는 메모. 회원은 메모가 있든 없든 같은 403 을 받는다. 이 테이블을 읽는 곳은 이 클래스뿐이다.
 *
 * <p>연결이 끝나면 읽을 수 없고, 다시 연결해도 새 연결에는 나타나지 않는다.
 */
@Service
@RequiredArgsConstructor
@ConditionalOnProperty(name = "fit.trainer.enabled", havingValue = "true")
class DeskNoteService {
    static final int MAX_NOTES = 200;
    private static final int MAX_LENGTH = 2000;
    private static final String SELECT =
        "SELECT note_id, body, version, created_at, updated_at FROM trainer_desk_notes WHERE link_id = :linkId";

    private final DeskGate gate;
    private final NamedParameterJdbcTemplate jdbc;

    @Transactional(readOnly = true)
    public NoteList list(String linkId) {
        gate.require(linkId, Role.TRAINER);
        return new NoteList(query(" ORDER BY updated_at DESC, note_id", params(linkId)));
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public NoteView add(String linkId, NoteRequest request) {
        gate.lock(linkId, Role.TRAINER);
        String requestId = DeskInput.requestId(request.requestId());
        String body = body(request.body());
        Optional<NoteView> sent =
            query(" AND request_id = :requestId", params(linkId).addValue("requestId", requestId)).stream().findFirst();
        if (sent.isPresent()) {
            // 그 뒤에 고친 메모면 처음 내용과 비교할 수 없으므로 다시 확인하게 한다.
            if (!sent.get().body().equals(body)) throw new DeskException(Reason.REQUEST_REUSED);
            return sent.get();
        }
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM trainer_desk_notes WHERE link_id = :linkId",
            params(linkId), Integer.class);
        if (count != null && count >= MAX_NOTES) throw new DeskException(Reason.LIMIT);

        String id = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO trainer_desk_notes (note_id, link_id, request_id, body, version, created_at, updated_at)"
                + " VALUES (:id, :linkId, :requestId, :body, 1, :now, :now)",
            params(linkId).addValue("id", id).addValue("requestId", requestId).addValue("body", body)
                .addValue("now", utcNow()));
        return find(linkId, id);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public NoteView change(String linkId, String id, NoteChange request) {
        gate.lock(linkId, Role.TRAINER);
        long version = DeskInput.version(request.version());
        String body = body(request.body());
        requireVersion(find(linkId, id), version);
        jdbc.update("UPDATE trainer_desk_notes SET body = :body, version = version + 1, updated_at = :now"
                + " WHERE note_id = :id AND link_id = :linkId",
            params(linkId).addValue("id", id).addValue("body", body).addValue("now", utcNow()));
        return find(linkId, id);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void delete(String linkId, String id, String versionText) {
        gate.lock(linkId, Role.TRAINER);
        requireVersion(find(linkId, id), DeskInput.versionParam(versionText));
        jdbc.update("DELETE FROM trainer_desk_notes WHERE note_id = :id AND link_id = :linkId",
            params(linkId).addValue("id", id));
    }

    /** 연결을 잠근 뒤에 부른다. 같은 연결의 메모는 그 잠금 안에서만 바뀐다. */
    private NoteView find(String linkId, String id) {
        if (!DeskInput.isId(id)) throw new DeskException(Reason.NOT_FOUND);
        return query(" AND note_id = :id", params(linkId).addValue("id", id)).stream().findFirst()
            .orElseThrow(() -> new DeskException(Reason.NOT_FOUND));
    }

    private static void requireVersion(NoteView note, long version) {
        if (note.version() != version) throw new DeskException(Reason.CONFLICT);
    }

    /** 줄바꿈과 탭은 남기고 다른 제어 문자는 지운다. */
    private static String body(String value) {
        if (value == null) throw DeskInput.invalid();
        String text = value.replace("\r\n", "\n").replaceAll("[\\p{Cntrl}&&[^\\n\\t]]", "").strip();
        if (text.isEmpty() || text.length() > MAX_LENGTH) throw DeskInput.invalid();
        return text;
    }

    private List<NoteView> query(String condition, MapSqlParameterSource params) {
        return jdbc.query(SELECT + condition, params, (rs, row) -> new NoteView(rs.getString("note_id"),
            rs.getString("body"), rs.getLong("version"),
            rs.getObject("created_at", LocalDateTime.class).toInstant(ZoneOffset.UTC),
            rs.getObject("updated_at", LocalDateTime.class).toInstant(ZoneOffset.UTC)));
    }

    private static MapSqlParameterSource params(String linkId) {
        return new MapSqlParameterSource("linkId", linkId);
    }

    private static LocalDateTime utcNow() {
        return LocalDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.MILLIS);
    }
}
