package com.fitcore.api.domain.trainer.account;

import lombok.RequiredArgsConstructor;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import com.fitcore.api.domain.trainer.account.AccountViews.AccountQueryType;
import com.fitcore.api.domain.trainer.account.AccountViews.AdminAccountSummary;
import com.fitcore.api.domain.trainer.privacy.PrivacyConsentService;
import com.fitcore.api.domain.user.enums.UserStatus;

/**
 * 역할·상태의 유일한 쓰기 경로. JPA 1차 캐시의 오래된 값을 보지 않도록 JDBC 로 매번 DB 를 읽는다.
 * 다른 테이블과 조인하지 않고 필요한 컬럼만 고른다(운영 collation 차이, 건강정보 유출 방지).
 */
@Component
@RequiredArgsConstructor
class AccountAccessStore {
    private static final String SELECT_ACCOUNT =
        "SELECT user_id, account_role, status, access_epoch, min_token_epoch"
            + " FROM user_profiles WHERE user_id = :userId AND is_deleted = 0";
    private static final String SUMMARY_COLUMNS =
        "SELECT user_id, nickname, email, status, account_role, created_at FROM user_profiles";
    private static final String REAL_ACCOUNT = "is_deleted = 0 AND sandbox_owner_id IS NULL";

    private final NamedParameterJdbcTemplate jdbc;
    private final PrivacyConsentService consents;

    record SocialIdentity(String socialAccountId, String userId) {
    }

    Optional<AccountSnapshot> find(String userId) {
        return queryAccount(SELECT_ACCOUNT, userId);
    }

    /** 트랜잭션 안에서 호출해야 한다. */
    Optional<AccountSnapshot> lock(String userId) {
        return queryAccount(SELECT_ACCOUNT + " FOR UPDATE", userId);
    }

    /**
     * lock() 으로 읽은 계정의 역할·상태를 바꾸고 epoch 를 1 올린다.
     *
     * @param endSessions true 면 지금까지 발급된 토큰을 모두 무효로 만든다.
     */
    AccountSnapshot change(AccountSnapshot before, AccountRole role, UserStatus status, boolean endSessions) {
        long epoch = before.epoch() + 1;
        AccountSnapshot after = new AccountSnapshot(before.userId(), role, status, epoch,
            endSessions ? epoch : before.minTokenEpoch());
        jdbc.update("UPDATE user_profiles SET account_role = :role, status = :status,"
                + " access_epoch = :epoch, min_token_epoch = :minTokenEpoch"
                + " WHERE user_id = :userId AND is_deleted = 0",
            new MapSqlParameterSource()
                .addValue("role", role.name())
                .addValue("status", status == null ? null : status.name(), Types.VARCHAR)
                .addValue("epoch", after.epoch())
                .addValue("minTokenEpoch", after.minTokenEpoch())
                .addValue("userId", after.userId()));
        // Invalidate the associated correction data in this transaction, even if the account is restored later.
        consents.withdrawAll(before.userId());
        return after;
    }

    /** 합성 계정이면 그 샌드박스의 소유자. 실제 계정이거나 없는 계정이면 비어 있다. */
    Optional<String> sandboxOwner(String userId) {
        return jdbc.queryForList(
            "SELECT sandbox_owner_id FROM user_profiles WHERE user_id = :userId AND sandbox_owner_id IS NOT NULL",
            new MapSqlParameterSource("userId", userId), String.class).stream().findFirst();
    }

    List<String> findOtherAdminIds(String userId) {
        return jdbc.queryForList(
            // 동시에 여러 행을 잠글 때 순서가 같아야 교착이 없다.
            "SELECT user_id FROM user_profiles WHERE account_role = 'ADMIN' AND is_deleted = 0 AND user_id <> :userId"
                + " ORDER BY user_id",
            new MapSqlParameterSource("userId", userId), String.class);
    }

    /** DB collation 이 대소문자를 구분하지 않을 수 있어 provider 와 subject 는 Java 에서 한 번 더 정확히 비교한다. */
    Optional<SocialIdentity> findSocialIdentity(String provider, String subject) {
        return jdbc.query(
            "SELECT id, user_id, provider, provider_id FROM social_accounts"
                + " WHERE provider = :provider AND provider_id = :subject",
            new MapSqlParameterSource().addValue("provider", provider).addValue("subject", subject),
            (rs, row) -> provider.equals(rs.getString("provider")) && subject.equals(rs.getString("provider_id"))
                ? Optional.of(new SocialIdentity(rs.getString("id"), rs.getString("user_id")))
                : Optional.<SocialIdentity>empty())
            .stream().flatMap(Optional::stream).findFirst();
    }

    /** 이 소셜 계정 행이 지금 이 사용자의 것인지. 위와 같은 이유로 id 는 Java 에서 정확히 비교한다. */
    boolean hasSocialAccount(String userId, String socialAccountId) {
        return jdbc.queryForList("SELECT id FROM social_accounts WHERE user_id = :userId",
            new MapSqlParameterSource("userId", userId), String.class).contains(socialAccountId);
    }

    /**
     * 이 로그인으로 만든 세션이 이 사용자의 것이고 아직 끝나지 않았는지. 세션을 만든 적이 없으면 비어 있다.
     * login_sessions 의 시각은 UTC 다. login_id 는 유일 인덱스로 찾고 위와 같은 이유로 Java 에서 정확히 비교한다.
     */
    Optional<Boolean> loginSessionActive(String userId, String loginId) {
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        return jdbc.query(
            "SELECT login_id, user_id, expires_at, revoked_at FROM login_sessions WHERE login_id = :loginId",
            new MapSqlParameterSource("loginId", loginId),
            (rs, row) -> loginId.equals(rs.getString("login_id")) && userId.equals(rs.getString("user_id"))
                && rs.getObject("revoked_at", LocalDateTime.class) == null
                && now.isBefore(rs.getObject("expires_at", LocalDateTime.class))).stream().findFirst();
    }

    /**
     * 관리자 화면에는 실제 계정만 나온다. 소유자 샌드박스의 합성 계정은 검색, 상세, 인원수 어디에도 없다.
     *
     * @param ownerId 소유자로 표시할 사용자. 모르면 null
     */
    List<AdminAccountSummary> search(
        AccountQueryType queryType, String query, AccountRole role, UserStatus status, int limit, long offset,
        String ownerId) {
        MapSqlParameterSource params = new MapSqlParameterSource().addValue("limit", limit).addValue("offset", offset);
        String where = searchCondition(queryType, query, role, status, params);
        return jdbc.query(SUMMARY_COLUMNS + where + " ORDER BY created_at DESC, user_id LIMIT :limit OFFSET :offset",
            params, (rs, row) -> toSummary(rs, ownerId));
    }

    long countSearch(AccountQueryType queryType, String query, AccountRole role, UserStatus status) {
        MapSqlParameterSource params = new MapSqlParameterSource();
        String where = searchCondition(queryType, query, role, status, params);
        Long count = jdbc.queryForObject("SELECT COUNT(*) FROM user_profiles" + where, params, Long.class);
        return count == null ? 0 : count;
    }

    /** @param ownerId 소유자로 표시할 사용자. 모르면 null */
    Map<String, AdminAccountSummary> findSummaries(Collection<String> userIds, String ownerId) {
        if (userIds.isEmpty()) {
            return Map.of();
        }
        return jdbc.query(SUMMARY_COLUMNS + " WHERE " + REAL_ACCOUNT + " AND user_id IN (:userIds)",
                new MapSqlParameterSource("userIds", userIds), (rs, row) -> toSummary(rs, ownerId))
            .stream().collect(Collectors.toMap(AdminAccountSummary::accountId, Function.identity()));
    }

    private Optional<AccountSnapshot> queryAccount(String sql, String userId) {
        return jdbc.query(sql, new MapSqlParameterSource("userId", userId),
            (rs, row) -> new AccountSnapshot(
                rs.getString("user_id"),
                AccountRole.valueOf(rs.getString("account_role")),
                toStatus(rs.getString("status")),
                rs.getLong("access_epoch"),
                rs.getLong("min_token_epoch"))).stream().findFirst();
    }

    private static String searchCondition(
        AccountQueryType queryType, String query, AccountRole role, UserStatus status, MapSqlParameterSource params) {
        StringBuilder where = new StringBuilder(" WHERE " + REAL_ACCOUNT);
        if (query != null) {
            String lowered = query.toLowerCase(Locale.ROOT);
            if (queryType == AccountQueryType.EMAIL_EXACT) {
                where.append(" AND LOWER(email) = :query");
                params.addValue("query", lowered);
            } else {
                where.append(" AND LOWER(nickname) LIKE :query ESCAPE '!'");
                params.addValue("query",
                    lowered.replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%");
            }
        }
        if (role != null) {
            where.append(" AND account_role = :role");
            params.addValue("role", role.name());
        }
        if (status != null) {
            where.append(" AND status = :status");
            params.addValue("status", status.name());
        }
        return where.toString();
    }

    private static AdminAccountSummary toSummary(ResultSet rs, String ownerId) throws SQLException {
        String userId = rs.getString("user_id");
        AccountRole role = AccountRole.valueOf(rs.getString("account_role"));
        UserStatus status = toStatus(rs.getString("status"));
        LocalDateTime createdAt = rs.getObject("created_at", LocalDateTime.class);
        return new AdminAccountSummary(
            userId,
            rs.getString("nickname"),
            maskEmail(rs.getString("email")),
            status,
            role,
            new AccountSnapshot(userId, role, status, 0, 0).trainerStatus(),
            // user_profiles.created_at 은 JPA 감사 기능이 서버 시간대로 저장한다.
            toInstant(createdAt),
            userId.equals(ownerId));
    }

    private static Instant toInstant(LocalDateTime value) {
        return value == null ? null : value.atZone(ZoneId.systemDefault()).toInstant();
    }

    private static UserStatus toStatus(String value) {
        return value == null ? null : UserStatus.valueOf(value);
    }

    static String maskEmail(String email) {
        int at = email == null ? -1 : email.indexOf('@');
        return at <= 0 ? "***" : email.substring(0, Math.min(2, at - 1)) + "***" + email.substring(at);
    }
}
