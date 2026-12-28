package com.fitcore.api.domain.trainer.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Named.named;
import static org.junit.jupiter.params.provider.Arguments.arguments;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.SQLSyntaxErrorException;
import java.sql.SQLTransactionRollbackException;
import java.sql.SQLTransientException;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;
import java.util.stream.Stream;

import javax.sql.DataSource;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.http.MediaType;
import org.springframework.jdbc.BadSqlGrammarException;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fitcore.api.domain.trainer.privacy.ConsentPurpose;
import com.fitcore.api.domain.trainer.privacy.PrivacyConsentService;
import com.fitcore.api.domain.trainer.pt.PtAppointmentService;
import com.fitcore.api.domain.trainer.sessions.PtSessionService;
import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.domain.user.repository.UserRepository;
import com.fitcore.api.global.auth.PrincipalDetails;
import com.fitcore.api.global.auth.jwt.JwtFilter;
import com.fitcore.api.global.auth.jwt.TokenProvider;

/**
 * MariaDB 의 잠금 대기 시간 초과는 오류 1205, SQLState HY000 이다. HY000 은 "일반 오류"라 Spring 이 분류하지 못하고
 * UncategorizedSQLException 으로 던진다. H2 는 같은 상황을 다른 오류로 알리므로 H2 의 진짜 시간 초과(PtAcceptanceTest)로는
 * 이 경로를 볼 수 없다.
 *
 * <p>그래서 연결만 감싸 잠금 문장의 실행을 합성 SQLException 으로 끝낸다. 예외 변환, 트랜잭션, 컨트롤러, 전역 처리기, 나머지
 * SQL 은 모두 실제다. 진짜 InnoDB 의 대기와 롤백은 재현하지 않으므로 MariaDB 에서도 따로 확인해야 한다.
 */
@SpringBootTest(properties = {
    "fit.trainer.enabled=true", "fit.trainer.pt.enabled=true", "fit.trainer.pt.sessions.enabled=true",
    "fit.trainer.sharing-sweep-ms=86400000"})
@Import(PtMariaLockTest.FaultyDatabase.class)
@AutoConfigureMockMvc
@ActiveProfiles("test")
class PtMariaLockTest {
    private static final ZoneId KST = ZoneId.of("Asia/Seoul");
    private static final LocalDate MONDAY = LocalDate.of(2027, 3, 1);
    private static final String BUSY = "TRAINER_PT_BUSY";

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private FaultyDatabase database;
    @Autowired
    private TokenProvider tokens;
    @Autowired
    private UserRepository users;
    @Autowired
    private PrivacyConsentService privacy;
    @Autowired
    private PtAppointmentService calendar;
    @Autowired
    private PtSessionService sessions;

    private final ObjectMapper json = new ObjectMapper();

    private String trainer;
    private String member;
    private String link;

    /** 쓰기와, 그 쓰기가 막히는 JDBC 잠금. */
    private enum Write {
        REGISTRATION("trainer_links"), COMPLETION("trainer_pt_appointments"), CORRECTION("trainer_pt_appointments");

        private final String table;

        Write(String table) {
            this.table = table;
        }

        boolean locksWith(String sql) {
            return sql.contains(" FROM " + table + " WHERE ") && sql.endsWith(" FOR UPDATE");
        }
    }

    /** 몇 번을 보내도 같은 requestId 와 내용인 요청, 그리고 기록된 뒤의 등록/완료/차감/잔여. */
    private record Request(String path, String body, String recorded) { }

    @BeforeEach
    void setUp() throws Exception {
        at("08:00");
        trainer = user("TRAINER");
        member = user("MEMBER");
        link = connect();
    }

    @AfterEach
    void restore() {
        database.failOnce(sql -> false, null);
        SecurityContextHolder.clearContext();
    }

    // ------------------------------------------------------------ 1205, HY000

    static Stream<Arguments> lockWaitTimeouts() {
        return Stream.of(Write.values()).flatMap(write -> Stream.of(
            arguments(write, named("SQLException",
                new SQLException("(conn=7) Lock wait timeout exceeded; try restarting transaction", "HY000", 1205))),
            arguments(write, named("SQLTransientException",
                new SQLTransientException("(conn=7) Lock wait timeout exceeded; try restarting transaction", "HY000", 1205)))));
    }

    /** 잠금을 얻지 못한 쓰기는 모두 되돌려진 409 이고, 같은 번호로 다시 보내면 한 번만 기록된다. */
    @ParameterizedTest
    @MethodSource("lockWaitTimeouts")
    void aLockWaitTimeoutIsBusyAndTheSameRequestIsThenRecordedOnce(Write write, SQLException timeout) throws Exception {
        Request request = prepare(write);
        JsonNode before = summary();
        int events = events();

        Fault fault = database.failOnce(write::locksWith, timeout);
        MvcResult refused = send(request);

        assertThat(fault.fired).as("잠금 문장까지 갔다").isTrue();
        assertBusy(refused);
        assertThat(refused.getResolvedException()).isInstanceOf(CannotAcquireLockException.class);
        assertThat(NestedExceptionUtils.getRootCause(refused.getResolvedException())).isSameAs(timeout);
        // MariaDB 는 1205 에서 기본적으로 그 문장만 되돌린다. 먼저 얻은 잠금은 트랜잭션이 끝나야 풀린다.
        assertThat(fault.ending).isEqualTo("rollback");
        assertThat(events()).isEqualTo(events);
        assertThat(summary()).isEqualTo(before);

        JsonNode recorded = ok(send(request));
        assertThat(counts(recorded)).isEqualTo(request.recorded());
        assertThat(ok(send(request))).isEqualTo(recorded);
        assertThat(events()).isEqualTo(events + 1);
    }

    /** 이미 Spring 이 분류하던 교착은 그대로 409 다. */
    @ParameterizedTest
    @EnumSource(Write.class)
    void aDeadlockIsStillBusy(Write write) throws Exception {
        Request request = prepare(write);
        SQLException deadlock = new SQLTransactionRollbackException("(conn=7) Deadlock found", "40001", 1213);

        Fault fault = database.failOnce(write::locksWith, deadlock);
        MvcResult refused = send(request);

        assertThat(fault.fired).isTrue();
        assertBusy(refused);
        assertThat(refused.getResolvedException()).isInstanceOf(ConcurrencyFailureException.class).hasCause(deadlock);
        assertThat(fault.ending).isEqualTo("rollback");
        assertThat(counts(ok(send(request)))).isEqualTo(request.recorded());
    }

    // ------------------------------------------------------------ 바꾸면 안 되는 것

    static Stream<Arguments> otherFailures() {
        return Stream.of(Write.REGISTRATION, Write.COMPLETION).flatMap(write -> Stream.of(
            other(write, UncategorizedSQLException.class, "일반 HY000",
                new SQLException("Unknown error", "HY000", 1105)),
            other(write, UncategorizedSQLException.class, "잠금 테이블이 가득 찬 HY000",
                new SQLException("The total number of locks exceeds the lock table size", "HY000", 1206)),
            other(write, UncategorizedSQLException.class, "코드 없는 HY000",
                new SQLException("Lock wait timeout exceeded; try restarting transaction", "HY000")),
            other(write, UncategorizedSQLException.class, "SQLState 없는 1205",
                new SQLException("Lock wait timeout exceeded; try restarting transaction", null, 1205)),
            other(write, UncategorizedSQLException.class, "원인에만 있는 1205",
                new SQLException("Unknown error", "HY000", 1105, new SQLException("Lock wait timeout", "HY000", 1205))),
            other(write, BadSqlGrammarException.class, "SQLState 가 다른 1205",
                new SQLException("not a lock", "42000", 1205)),
            other(write, BadSqlGrammarException.class, "문법 오류",
                new SQLSyntaxErrorException("You have an error in your SQL syntax", "42000", 1064)),
            other(write, BadSqlGrammarException.class, "없는 테이블",
                new SQLSyntaxErrorException("Table doesn't exist", "42S02", 1146)),
            other(write, UnsupportedOperationException.class, "SQL 과 무관한 오류",
                new UnsupportedOperationException("synthetic"))));
    }

    private static Arguments other(Write write, Class<?> expected, String name, Exception failure) {
        Named<Exception> named = named(name, failure);
        return arguments(write, named, expected);
    }

    /** 같은 잠금 문장에서 난 다른 실패는 바쁨으로 숨기지 않는다. 예외의 종류와 원인이 그대로고 500 이며, 역시 되돌려진다. */
    @ParameterizedTest
    @MethodSource("otherFailures")
    void anyOtherFailureAtTheSameLockPropagatesUnchanged(Write write, Exception failure, Class<?> expected)
        throws Exception {
        Request request = prepare(write);
        int events = events();

        Fault fault = database.failOnce(write::locksWith, failure);
        MvcResult failed = send(request);

        assertThat(fault.fired).isTrue();
        assertUnchanged(failed, failure, expected);
        assertThat(fault.ending).isEqualTo("rollback");
        assertThat(events()).isEqualTo(events);
        assertThat(counts(ok(send(request)))).isEqualTo(request.recorded());
    }

    /** 1205 라도 잠금을 얻는 문장이 아니면 바꾸지 않는다. */
    @Test
    void theSameErrorOutsideALockIsNotTranslated() throws Exception {
        SQLException timeout = new SQLException("Lock wait timeout exceeded", "HY000", 1205);

        Fault fault = database.failOnce(
            sql -> sql.contains(" FROM trainer_pt_appointments WHERE ") && !sql.endsWith(" FOR UPDATE"), timeout);
        MvcResult failed = call(member, get(base() + "/sessions/summary"));

        assertThat(fault.fired).isTrue();
        assertUnchanged(failed, timeout, UncategorizedSQLException.class);
    }

    // ------------------------------------------------------------ 확인

    /** 409 는 버전 충돌일 수도 있어 코드까지 본다. SQL 이나 식별자는 응답에 없다. */
    private void assertBusy(MvcResult result) throws Exception {
        assertThat(result.getResponse().getStatus()).as(text(result)).isEqualTo(409);
        assertThat(json.readTree(text(result)).path("code").asText()).isEqualTo(BUSY);
        assertHidden(result);
    }

    private void assertUnchanged(MvcResult result, Exception failure, Class<?> expected) {
        assertThat(result.getResponse().getStatus()).as(text(result)).isEqualTo(500);
        assertThat(text(result)).doesNotContain(BUSY);
        assertHidden(result);
        Exception seen = result.getResolvedException();
        assertThat(seen).isExactlyInstanceOf(expected);
        assertThat(failure instanceof SQLException ? seen.getCause() : seen).isSameAs(failure);
    }

    private void assertHidden(MvcResult result) {
        assertThat(text(result)).doesNotContain(link, trainer, member, "SELECT", "Lock wait", "conn=");
    }

    /** 등록/완료/차감/잔여 */
    private static String counts(JsonNode summary) {
        return summary.path("registered") + "/" + summary.path("completed") + "/" + summary.path("deducted") + "/"
            + summary.path("remaining");
    }

    private int events() {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM trainer_pt_session_events WHERE link_id = ?",
            Integer.class, link);
        return count == null ? 0 : count;
    }

    // ------------------------------------------------------------ 요청

    /** 등록은 빈 원장에, 완료는 등록 10회 뒤의 끝난 확정 수업에, 정정은 그 완료에 보낸다. */
    private Request prepare(Write write) throws Exception {
        Request registration = new Request("/grants",
            "{\"version\":0,\"requestId\":\"%s\",\"quantity\":10}".formatted(uuid()), "10/0/0/10");
        if (write == Write.REGISTRATION) {
            return registration;
        }
        ok(send(registration));
        JsonNode lesson = confirmed();
        at("11:00");
        Request completion = new Request("/appointments/" + lesson.path("id").asText() + "/outcome",
            "{\"version\":1,\"requestId\":\"%s\",\"appointmentVersion\":%s,\"outcome\":\"COMPLETED\"}"
                .formatted(uuid(), lesson.path("version")), "10/1/1/9");
        if (write == Write.COMPLETION) {
            return completion;
        }
        ok(send(completion));
        String completed = jdbc.queryForObject("SELECT event_id FROM trainer_pt_session_events"
            + " WHERE link_id = ? AND kind = 'COMPLETED'", String.class, link);
        return new Request("/reversals",
            "{\"version\":2,\"requestId\":\"%s\",\"eventId\":\"%s\",\"reason\":\"WRONG_OUTCOME\"}"
                .formatted(uuid(), completed), "10/0/0/10");
    }

    private MvcResult send(Request request) throws Exception {
        return call(trainer, post(base() + "/sessions" + request.path()).content(request.body()));
    }

    private JsonNode summary() throws Exception {
        return ok(call(member, get(base() + "/sessions/summary")));
    }

    private JsonNode confirmed() throws Exception {
        JsonNode proposed = body(call(trainer, post(base() + "/appointments").content(
            "{\"date\":\"%s\",\"startTime\":\"10:00\",\"endTime\":\"11:00\"}".formatted(MONDAY))), 201);
        return ok(call(member, post(base() + "/appointments/" + proposed.path("id").asText() + "/accept")
            .content("{\"version\":" + proposed.path("version") + "}")));
    }

    private String base() {
        return "/api/trainer/pt/links/" + link;
    }

    private MvcResult call(String actor, MockHttpServletRequestBuilder request) throws Exception {
        UsernamePasswordAuthenticationToken login = new UsernamePasswordAuthenticationToken(
            new PrincipalDetails(users.findById(actor).orElseThrow()), null, List.of());
        MvcResult result = mockMvc.perform(request.contentType(MediaType.APPLICATION_JSON)
            .header(JwtFilter.AUTHORIZATION_HEADER, "Bearer " + tokens.createToken(login, null))).andReturn();
        assertThat(result.getResponse().getHeader("Cache-Control")).contains("no-store");
        return result;
    }

    private JsonNode ok(MvcResult result) throws Exception {
        return body(result, 200);
    }

    private JsonNode body(MvcResult result, int status) throws Exception {
        assertThat(result.getResponse().getStatus()).as(text(result)).isEqualTo(status);
        return json.readTree(text(result));
    }

    private static String text(MvcResult result) {
        return new String(result.getResponse().getContentAsByteArray(), StandardCharsets.UTF_8);
    }

    // ------------------------------------------------------------ 준비

    private void at(String time) {
        Clock now = Clock.fixed(MONDAY.atTime(LocalTime.parse(time)).atZone(KST).toInstant(), KST);
        ReflectionTestUtils.setField(calendar, "clock", now);
        ReflectionTestUtils.setField(sessions, "clock", now);
    }

    private String user(String role) {
        String userId = users.saveAndFlush(UserProfileEntity.builder().email(uuid() + "@fitcore.test").build()).getUserId();
        jdbc.update("UPDATE user_profiles SET account_role = ?, status = 'ACTIVE', access_epoch = access_epoch + 1"
            + " WHERE user_id = ?", role, userId);
        if (role.equals("TRAINER")) {
            jdbc.update("INSERT INTO trainer_member_capacities (trainer_id, max_members, updated_at) VALUES (?, 5, ?)",
                userId, LocalDateTime.of(2026, 12, 29, 0, 0));
        } else {
            privacy.grant(userId, ConsentPurpose.SERVICE, ConsentPurpose.SERVICE.version());
        }
        return userId;
    }

    private String connect() throws Exception {
        String code = ok(call(trainer, post("/api/trainer/members/code"))).path("code").asText();
        String application = ok(call(member, post("/api/trainer/members/applications")
            .content("{\"code\":\"%s\"}".formatted(code)))).path("applicationId").asText();
        return ok(call(trainer, post("/api/trainer/members/{id}/approve", application))).path("linkId").asText();
    }

    private static String uuid() {
        return UUID.randomUUID().toString();
    }

    // ------------------------------------------------------------ 합성 오류

    /** 한 번만 나는 오류와, 그 오류가 난 연결의 트랜잭션이 어떻게 끝났는지. */
    private static final class Fault {
        private final Predicate<String> statement;
        private final Exception failure;
        private volatile boolean fired;
        private volatile String ending;

        private Fault(Predicate<String> statement, Exception failure) {
            this.statement = statement;
            this.failure = failure;
        }
    }

    /**
     * 실제 H2 연결을 쓰되 고른 문장의 실행만 정해 둔 예외로 끝낸다. PtBridgeTest 가 이 패키지를 통째로 스캔하므로 컴포넌트나
     * 설정 클래스로 두지 않고 Import 로만 등록한다.
     */
    static class FaultyDatabase implements BeanPostProcessor {
        private volatile Fault next;

        private Fault failOnce(Predicate<String> statement, Exception failure) {
            Fault fault = new Fault(statement, failure);
            next = fault;
            return fault;
        }

        @Override
        public Object postProcessAfterInitialization(Object bean, String beanName) {
            if (bean instanceof DataSource source) {
                return new DelegatingDataSource(source) {
                    @Override
                    public Connection getConnection() throws SQLException {
                        return watched(super.getConnection());
                    }
                };
            }
            return bean;
        }

        private Connection watched(Connection connection) {
            AtomicReference<Fault> struck = new AtomicReference<>();
            return proxy(Connection.class, (self, method, args) -> {
                Object result = invoke(connection, method, args);
                Fault fault = next;
                if (method.getName().equals("prepareStatement") && fault != null && !fault.fired
                    && fault.statement.test((String) args[0])) {
                    return proxy(PreparedStatement.class, (statement, call, values) -> {
                        if (call.getName().equals("executeQuery")) {
                            fault.fired = true;
                            struck.set(fault);
                            throw fault.failure;
                        }
                        return invoke(result, call, values);
                    });
                }
                if (args == null && struck.get() != null && List.of("commit", "rollback").contains(method.getName())) {
                    struck.getAndSet(null).ending = method.getName();
                }
                return result;
            });
        }

        private static Object invoke(Object target, Method method, Object[] args) throws Throwable {
            try {
                return method.invoke(target, args);
            } catch (InvocationTargetException e) {
                throw e.getTargetException();
            }
        }

        private static <T> T proxy(Class<T> type, InvocationHandler handler) {
            return type.cast(Proxy.newProxyInstance(PtMariaLockTest.class.getClassLoader(), new Class<?>[] {type}, handler));
        }
    }
}
