package com.fitcore.api.domain.trainer.pt;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Named.named;
import static org.junit.jupiter.params.provider.Arguments.arguments;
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
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;
import java.util.stream.Stream;

import javax.sql.DataSource;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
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
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fitcore.api.domain.trainer.privacy.ConsentPurpose;
import com.fitcore.api.domain.trainer.privacy.PrivacyConsentService;
import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.domain.user.repository.UserRepository;
import com.fitcore.api.global.auth.PrincipalDetails;
import com.fitcore.api.global.auth.jwt.JwtFilter;
import com.fitcore.api.global.auth.jwt.TokenProvider;

/**
 * V24 예약이 JDBC 로 행을 잠그는 네 문장에서 MariaDB 의 잠금 대기 시간 초과(1205, HY000)가 났을 때. Spring 은 HY000 을
 * 분류하지 못해 UncategorizedSQLException 으로 던지고, H2 의 진짜 시간 초과(PtAppointmentTest)는 다른 오류라 이 경로를
 * 지나지 않는다.
 *
 * <p>PtMariaLockTest 처럼 연결만 감싸 고른 문장의 실행을 합성 예외로 끝낸다. 예외 변환, 트랜잭션, 컨트롤러, 나머지 SQL 은
 * 실제다. 진짜 InnoDB 의 대기와 문장 단위 롤백, JPA 로 잠그는 계정 행은 다루지 않는다.
 */
@SpringBootTest(properties = {
    "fit.trainer.enabled=true", "fit.trainer.pt.enabled=true", "fit.trainer.sharing-sweep-ms=86400000"})
@Import(PtAppointmentMariaLockTest.FaultyDatabase.class)
@AutoConfigureMockMvc
@ActiveProfiles("test")
class PtAppointmentMariaLockTest {
    private static final String BUSY = "TRAINER_PT_BUSY";
    private static final String TIMEOUT = "(conn=7) Lock wait timeout exceeded; try restarting transaction";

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

    private final ObjectMapper json = new ObjectMapper();
    private final LocalDate day = LocalDate.now(ZoneId.of("Asia/Seoul")).plusDays(7);

    private String trainer;
    private String member;
    private String link;

    /** 실행 순서대로 적은 JDBC 잠금 문장. 참가자의 두 문장은 사람마다 한 번씩 실행된다. */
    private enum Lock {
        LINK("trainer_links"), PARTICIPANT_UPSERT("trainer_pt_participants"), PARTICIPANT("trainer_pt_participants"),
        APPOINTMENT("trainer_pt_appointments");

        private final String table;

        Lock(String table) {
            this.table = table;
        }

        boolean runs(String sql) {
            return this == PARTICIPANT_UPSERT ? sql.startsWith("INSERT INTO " + table + " ")
                : sql.contains(" FROM " + table + " WHERE ") && sql.endsWith(" FOR UPDATE");
        }
    }

    /** 쓰기와, 한 번만 반영됐을 때 저장된 상태와 버전. */
    private enum Write {
        CREATE("PENDING:1"), RESCHEDULE("PENDING:2"), ACCEPT("CONFIRMED:2"), DECLINE("DECLINED:2"), CANCEL("CANCELLED:2");

        private final String stored;

        Write(String stored) {
            this.stored = stored;
        }
    }

    private record Request(String actor, String path, String body, int success) { }

    @BeforeEach
    void setUp() throws Exception {
        trainer = user("TRAINER");
        member = user("MEMBER");
        link = connect();
    }

    @AfterEach
    void restore() {
        database.failOnce(sql -> false, 0, null);
        SecurityContextHolder.clearContext();
    }

    // ------------------------------------------------------------ 1205, HY000

    /** 만들 때는 잠글 일정 행이 아직 없다. */
    static Stream<Arguments> lockWaitTimeouts() {
        return Stream.of(Write.values()).flatMap(write -> Stream.of(Lock.values())
            .filter(lock -> write != Write.CREATE || lock != Lock.APPOINTMENT)
            .flatMap(lock -> Stream.of(
                arguments(write, lock, named("SQLException", new SQLException(TIMEOUT, "HY000", 1205))),
                arguments(write, lock, named("SQLTransientException", new SQLTransientException(TIMEOUT, "HY000", 1205))))));
    }

    /** 요청 번호가 없으므로, 409 뒤에 같은 요청을 다시 보내도 되는 것은 아무것도 남지 않았을 때뿐이다. */
    @ParameterizedTest
    @MethodSource("lockWaitTimeouts")
    void aLockWaitTimeoutIsBusyAndTheSameRequestThenTakesEffectOnce(Write write, Lock lock, SQLException timeout)
        throws Exception {
        Request request = prepare(write);
        List<Map<String, Object>> before = rows();

        Fault fault = database.failOnce(lock::runs, 0, timeout);
        MvcResult refused = send(request);

        assertThat(fault.fired).as("잠금 문장까지 갔다").isTrue();
        assertBusy(refused);
        assertThat(refused.getResolvedException()).isInstanceOf(CannotAcquireLockException.class);
        assertThat(NestedExceptionUtils.getRootCause(refused.getResolvedException())).isSameAs(timeout);
        assertThat(fault.ending).isEqualTo("rollback");
        assertThat(rows()).isEqualTo(before);

        assertTakesEffectOnce(write, request);
    }

    /** MariaDB 는 1205 에서 그 문장만 되돌린다. 먼저 만든 첫 참가자 행은 트랜잭션까지 롤백돼야 사라진다. */
    @ParameterizedTest
    @EnumSource(value = Lock.class, names = {"PARTICIPANT_UPSERT", "PARTICIPANT"})
    void aTimeoutOnTheSecondParticipantAlsoUndoesTheFirst(Lock lock) throws Exception {
        Request request = prepare(Write.CREATE);
        assertThat(participants()).isEmpty();

        Fault fault = database.failOnce(lock::runs, 1, new SQLException(TIMEOUT, "HY000", 1205));
        MvcResult refused = send(request);

        assertThat(fault.fired).isTrue();
        assertBusy(refused);
        assertThat(fault.ending).isEqualTo("rollback");
        assertThat(participants()).isEmpty();
        assertThat(rows()).isEmpty();

        assertTakesEffectOnce(Write.CREATE, request);
        assertThat(participants()).containsExactlyInAnyOrder(trainer, member);
    }

    /** 이미 Spring 이 분류하던 교착은 그대로 409 다. */
    @ParameterizedTest
    @EnumSource(Lock.class)
    void aDeadlockIsStillBusy(Lock lock) throws Exception {
        Request request = prepare(Write.ACCEPT);
        SQLException deadlock = new SQLTransactionRollbackException("(conn=7) Deadlock found", "40001", 1213);

        Fault fault = database.failOnce(lock::runs, 0, deadlock);
        MvcResult refused = send(request);

        assertThat(fault.fired).isTrue();
        assertBusy(refused);
        assertThat(refused.getResolvedException()).isInstanceOf(ConcurrencyFailureException.class).hasCause(deadlock);
        assertThat(fault.ending).isEqualTo("rollback");
        assertTakesEffectOnce(Write.ACCEPT, request);
    }

    // ------------------------------------------------------------ 바꾸면 안 되는 것

    static Stream<Arguments> otherFailures() {
        return Stream.of(Lock.values()).flatMap(lock -> Stream.of(
            arguments(lock, named("일반 HY000", new SQLException("Unknown error", "HY000", 1105)),
                UncategorizedSQLException.class),
            arguments(lock, named("잠금 테이블이 가득 찬 HY000",
                new SQLException("The total number of locks exceeds the lock table size", "HY000", 1206)),
                UncategorizedSQLException.class),
            arguments(lock, named("코드 없는 HY000", new SQLException(TIMEOUT, "HY000")), UncategorizedSQLException.class),
            arguments(lock, named("SQLState 없는 1205", new SQLException(TIMEOUT, null, 1205)),
                UncategorizedSQLException.class),
            arguments(lock, named("원인에만 있는 1205",
                new SQLException("Unknown error", "HY000", 1105, new SQLException(TIMEOUT, "HY000", 1205))),
                UncategorizedSQLException.class),
            arguments(lock, named("SQLState 가 다른 1205", new SQLException("not a lock", "42000", 1205)),
                BadSqlGrammarException.class),
            arguments(lock, named("없는 테이블", new SQLSyntaxErrorException("Table doesn't exist", "42S02", 1146)),
                BadSqlGrammarException.class),
            arguments(lock, named("SQL 과 무관한 오류", new UnsupportedOperationException("synthetic")),
                UnsupportedOperationException.class)));
    }

    /** 같은 잠금 문장에서 난 다른 실패는 바쁨으로 숨기지 않는다. 예외의 종류와 원인이 그대로고 500 이며, 역시 되돌려진다. */
    @ParameterizedTest
    @MethodSource("otherFailures")
    void anyOtherFailureAtTheSameLockPropagatesUnchanged(Lock lock, Exception failure, Class<?> expected)
        throws Exception {
        assertPropagates(Write.ACCEPT, lock::runs, failure, expected);
    }

    /** 1205 라도 잠금을 얻으려는 문장이 아니라 일정을 저장하는 문장이면 바꾸지 않는다. */
    @ParameterizedTest
    @EnumSource(value = Write.class, names = {"CREATE", "ACCEPT"})
    void theSameErrorFromAnOrdinaryWriteIsNotTranslated(Write write) throws Exception {
        String statement = (write == Write.CREATE ? "INSERT INTO" : "UPDATE") + " trainer_pt_appointments ";
        assertPropagates(write, sql -> sql.startsWith(statement), new SQLException(TIMEOUT, "HY000", 1205),
            UncategorizedSQLException.class);
    }

    // ------------------------------------------------------------ 확인

    private void assertPropagates(Write write, Predicate<String> statement, Exception failure, Class<?> expected)
        throws Exception {
        Request request = prepare(write);
        List<Map<String, Object>> before = rows();

        Fault fault = database.failOnce(statement, 0, failure);
        MvcResult failed = send(request);

        assertThat(fault.fired).isTrue();
        assertThat(failed.getResponse().getStatus()).as(text(failed)).isEqualTo(500);
        assertThat(text(failed)).doesNotContain(BUSY);
        assertHidden(failed);
        Exception seen = failed.getResolvedException();
        assertThat(seen).isExactlyInstanceOf(expected);
        assertThat(failure instanceof SQLException ? seen.getCause() : seen).isSameAs(failure);
        assertThat(fault.ending).isEqualTo("rollback");
        assertThat(rows()).isEqualTo(before);

        assertTakesEffectOnce(write, request);
    }

    /** 다시 보내면 반영되고, 한 번 더 보내면 겹침이나 예전 버전으로 거부돼 두 번 반영되지 않는다. */
    private void assertTakesEffectOnce(Write write, Request request) throws Exception {
        body(send(request), request.success());
        List<Map<String, Object>> after = rows();
        assertThat(after).extracting(row -> row.get("status") + ":" + row.get("version")).containsExactly(write.stored);

        MvcResult repeated = send(request);
        body(repeated, 409);
        assertThat(text(repeated)).doesNotContain(BUSY);
        assertThat(rows()).isEqualTo(after);
    }

    /** 409 는 겹침이나 버전 충돌일 수도 있어 코드까지 본다. */
    private void assertBusy(MvcResult result) throws Exception {
        assertThat(body(result, 409).path("code").asText()).isEqualTo(BUSY);
        assertHidden(result);
    }

    private void assertHidden(MvcResult result) {
        assertThat(text(result)).doesNotContain(link, trainer, member, "SELECT", "INSERT", "UPDATE", "Lock wait", "conn=");
    }

    private List<Map<String, Object>> rows() {
        return jdbc.queryForList("SELECT * FROM trainer_pt_appointments WHERE link_id = ?", link);
    }

    private List<String> participants() {
        return jdbc.queryForList("SELECT user_id FROM trainer_pt_participants WHERE user_id IN (?, ?)", String.class,
            trainer, member);
    }

    // ------------------------------------------------------------ 요청

    private Request prepare(Write write) throws Exception {
        Request creation = new Request(trainer, "", slot("10:00", "11:00"), 201);
        if (write == Write.CREATE) {
            return creation;
        }
        String path = "/" + body(send(creation), 201).path("id").asText() + "/" + write.name().toLowerCase(Locale.ROOT);
        return write == Write.RESCHEDULE
            ? new Request(trainer, path, slot("12:00", "13:00").replaceFirst("\\{", "{\"version\":1,"), 200)
            : new Request(member, path, "{\"version\":1}", 200);
    }

    private String slot(String start, String end) {
        return "{\"date\":\"%s\",\"startTime\":\"%s\",\"endTime\":\"%s\"}".formatted(day, start, end);
    }

    private MvcResult send(Request request) throws Exception {
        return call(request.actor(), post("/api/trainer/pt/links/" + link + "/appointments" + request.path())
            .content(request.body()));
    }

    private MvcResult call(String actor, MockHttpServletRequestBuilder request) throws Exception {
        UsernamePasswordAuthenticationToken login = new UsernamePasswordAuthenticationToken(
            new PrincipalDetails(users.findById(actor).orElseThrow()), null, List.of());
        MvcResult result = mockMvc.perform(request.contentType(MediaType.APPLICATION_JSON)
            .header(JwtFilter.AUTHORIZATION_HEADER, "Bearer " + tokens.createToken(login, null))).andReturn();
        assertThat(result.getResponse().getHeader("Cache-Control")).contains("no-store");
        return result;
    }

    private JsonNode body(MvcResult result, int status) throws Exception {
        assertThat(result.getResponse().getStatus()).as(text(result)).isEqualTo(status);
        return json.readTree(text(result));
    }

    private static String text(MvcResult result) {
        return new String(result.getResponse().getContentAsByteArray(), StandardCharsets.UTF_8);
    }

    // ------------------------------------------------------------ 준비

    private String user(String role) {
        String userId = users.saveAndFlush(UserProfileEntity.builder().email(UUID.randomUUID() + "@fitcore.test").build())
            .getUserId();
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
        String code = body(call(trainer, post("/api/trainer/members/code")), 200).path("code").asText();
        String application = body(call(member, post("/api/trainer/members/applications")
            .content("{\"code\":\"%s\"}".formatted(code))), 200).path("applicationId").asText();
        return body(call(trainer, post("/api/trainer/members/{id}/approve", application)), 200).path("linkId").asText();
    }

    // ------------------------------------------------------------ 합성 오류

    /** 한 번만 나는 오류와, 그 오류가 난 연결의 트랜잭션이 어떻게 끝났는지. */
    private static final class Fault {
        private final Predicate<String> statement;
        private final Exception failure;
        private int skip;
        private volatile boolean fired;
        private volatile String ending;

        private Fault(Predicate<String> statement, int skip, Exception failure) {
            this.statement = statement;
            this.skip = skip;
            this.failure = failure;
        }

        private synchronized boolean strikes(String sql) {
            return !fired && statement.test(sql) && skip-- == 0;
        }
    }

    /** 실제 H2 연결을 쓰되 고른 문장의 실행만 정해 둔 예외로 끝낸다. 다른 테스트가 스캔하지 않게 Import 로만 등록한다. */
    static class FaultyDatabase implements BeanPostProcessor {
        private volatile Fault next;

        /** @param skip 그대로 실행해 줄 같은 문장의 수 */
        private Fault failOnce(Predicate<String> statement, int skip, Exception failure) {
            Fault fault = new Fault(statement, skip, failure);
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
                if (method.getName().equals("prepareStatement") && fault != null && fault.strikes((String) args[0])) {
                    return proxy(PreparedStatement.class, (statement, call, values) -> {
                        if (List.of("executeQuery", "executeUpdate").contains(call.getName())) {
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
            return type.cast(Proxy.newProxyInstance(PtAppointmentMariaLockTest.class.getClassLoader(),
                new Class<?>[] {type}, handler));
        }
    }
}
