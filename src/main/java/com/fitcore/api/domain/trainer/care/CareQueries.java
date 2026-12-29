package com.fitcore.api.domain.trainer.care;

import lombok.RequiredArgsConstructor;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

/** 회원 수와 관계없이 쿼리 수가 같도록 ID 를 모아 읽는다. 쓰기는 없다. */
@Component
@RequiredArgsConstructor
class CareQueries {
    private static final int CHUNK = 500;

    private final NamedParameterJdbcTemplate jdbc;

    /**
     * sql 의 {@code :ids} 에 ID 를 넣어 읽는다. 비어 있으면 읽지 않고, 아주 많을 때만 나눠 읽는다. mapper 가 null 을 준 행은 뺀다.
     */
    <T> List<T> in(Collection<String> ids, String sql, Map<String, ?> params, RowMapper<T> mapper) {
        List<String> all = List.copyOf(Set.copyOf(ids));
        List<T> rows = new ArrayList<>();
        for (int from = 0; from < all.size(); from += CHUNK) {
            rows.addAll(jdbc.query(sql, new MapSqlParameterSource(params)
                .addValue("ids", all.subList(from, Math.min(from + CHUNK, all.size()))), mapper));
        }
        rows.removeIf(Objects::isNull);
        return rows;
    }

    <T> List<T> all(String sql, RowMapper<T> mapper) {
        return jdbc.query(sql, new MapSqlParameterSource(), mapper);
    }

    /** 70.00 과 70 을 같게 적는다. 승인한 미리보기의 해시도 이 모양으로 만든다 (ShareItems). */
    static BigDecimal plain(BigDecimal value) {
        if (value == null) return null;
        BigDecimal stripped = value.stripTrailingZeros();
        return stripped.scale() < 0 ? stripped.setScale(0) : stripped;
    }
}
