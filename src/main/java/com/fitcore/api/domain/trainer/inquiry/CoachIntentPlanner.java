package com.fitcore.api.domain.trainer.inquiry;

import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectReader;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fitcore.api.domain.trainer.account.TrainerAccess;
import com.fitcore.api.domain.trainer.paid.PaidAiException;
import com.fitcore.api.domain.trainer.paid.PaidAiInterceptor;
import com.fitcore.api.global.auth.SandboxPrincipal;
import com.fitcore.api.global.common.util.SecurityUtils;

/**
 * 신규 경로는 안전한 어휘와 문맥 열거값만, 이전 경로는 개념과 후보 열거값만 모델에 보낸다.
 * AI 서버와의 약속은 PLAN.md 에 있다.
 *
 * <p>AI 서버에 이 경로가 있는지, 횟수, 금액 예약, 정산은 aiRestClient 에 걸린 PaidAiInterceptor 가 맡는다. 다시 보내지
 * 않으며, 조금이라도 확실하지 않으면 null 이다. 고른 도구의 권한은 그 도구가 따로 확인한다.
 */
@Slf4j
@Service
@ConditionalOnProperty(prefix = "fit.trainer", name = {"enabled", "help.enabled"}, havingValue = "true")
public class CoachIntentPlanner {
    private static final List<String> CONCEPTS = List.of("PT", "REMAINING", "SCHEDULE", "UNBOOKED", "WORKOUT",
        "INACTIVE", "ATTENDANCE", "BENCH", "TREND", "PLATEAU", "ENERGY", "DEFICIT", "PROTEIN", "TARGET", "BODY",
        "GUIDE");
    /** 계약의 주제 중 하나지만 도구가 아니다. 받아도 보내지 않고, 고를 것이 없으면 null 로 답한다. */
    private static final String NO_TOOL = "UNKNOWN";
    private static final List<String> TOPICS = List.of("GUIDE", NO_TOOL, "PT_BALANCE", "PT_UNSCHEDULED", "INACTIVE",
        "AGENDA", "ATTENDANCE", "WORKOUT_DATES", "BENCH_TREND", "PLATEAU", "CALORIE_DEFICIT", "PROTEIN_GOAL",
        "BODY_TREND");

    private static final int VERSION = 1;
    private static final int MAX_BODY = 1024;
    private static final ObjectReader JSON = JsonMapper.builder().build().reader()
        .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS, DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);

    private final RestClient aiRestClient;
    private final SecurityUtils securityUtils;
    private final TrainerAccess access;
    private final boolean enabled;

    private record Plan(int version, List<String> concepts, List<String> candidates) {
    }

    CoachIntentPlanner(RestClient aiRestClient, SecurityUtils securityUtils, TrainerAccess access,
                       @Value("${fit.trainer.help.planner-enabled:false}") boolean enabled) {
        this.aiRestClient = aiRestClient;
        this.securityUtils = securityUtils;
        this.access = access;
        this.enabled = enabled;
    }

    /**
     * 트랜잭션 밖에서 부른다. 안에서 부르면 보내지 않고 null 이다.
     *
     * @param concepts   질문에서 찾은 개념. CONCEPTS 에 없는 값이 하나라도 있으면 보내지 않는다.
     * @param candidates 고를 수 있는 주제. TOPICS 에 없는 값이 하나라도 있으면 보내지 않는다.
     * @return 모델이 실제로 고른 candidates 중 하나. 고르지 않았거나, 거절됐거나, 확인하지 못했으면 null
     */
    public String select(List<String> concepts, List<String> candidates) {
        if (!enabled) {
            return null;
        }
        Plan plan = new Plan(VERSION, allowed(concepts, CONCEPTS),
            allowed(candidates, TOPICS).stream().filter(topic -> !NO_TOOL.equals(topic)).toList());
        if (plan.concepts().isEmpty() || plan.candidates().isEmpty()) {
            return null;
        }
        try {
            String trainerId = securityUtils.getCurrentUserId();
            // epoch 를 먼저 읽어야 그 사이의 변경이 무효 쪽으로 처리된다 (TrainerAccess).
            long epoch = access.epoch(trainerId);
            access.requireTrainer(trainerId);
            if (foreignPersona()) {
                return null;
            }
            String tool = ask(plan);
            return access.sameEpoch(trainerId, epoch) ? tool : null;
        } catch (RuntimeException e) {
            // 예외 메시지에는 주소나 응답이 섞일 수 있어 종류만 남긴다.
            return refused(e.getClass().getSimpleName());
        }
    }

    /** 샌드박스 로그인인데 그 소유자의 합성 계정이 아닌지. 보통 로그인에는 관여하지 않는다. */
    private static boolean foreignPersona() {
        Authentication login = SecurityContextHolder.getContext().getAuthentication();
        return login != null && login.getPrincipal() instanceof SandboxPrincipal sandbox
            && !sandbox.getOwnerId().equals(sandbox.getUser().getSandboxOwnerId());
    }

    /** 정해진 낱말을 정해진 순서로 다시 만든다. 받은 글자, 순서, 중복은 내보내지 않는다. */
    private static List<String> allowed(List<String> values, List<String> known) {
        if (values == null || !new HashSet<>(known).containsAll(values)) {
            return List.of();
        }
        return known.stream().filter(values::contains).toList();
    }

    private record SemanticPlan(int version, List<String> terms, boolean selected, String topic, String period) {
        @Override public String toString() { return "[redacted]"; }
    }

    record Tool(CoachIntent.Subject subject, CoachIntent.When period) {}

    /**
     * How one planning step ended. NOT_SENT was refused by the paid gate before anything left this server. FAILED does not
     * say whether the request arrived. Only modelRan, read from the receipt of this reservation, says that a model answered.
     */
    private enum Exit { DISABLED, NO_TERMS, NOT_PERMITTED, NOT_SENT, FAILED, NO_RECEIPT, REVOKED, REFUSED, ACCEPTED }

    /** Fixed words only. Never the question, its terms, an account or a link. */
    private static void route(Exit exit, boolean attempted, boolean modelRan) {
        log.info("event=coach_route stage=PLANNER exit={} attempted={} modelRan={}", exit, attempted, modelRan);
    }

    /** null means unavailable (local fallback). Empty means an explicit refusal, never fallback. */
    List<Tool> interpret(String dated, boolean selected, CoachIntent.Subject last, CoachIntent.When period) {
        if (!enabled) {
            route(Exit.DISABLED, false, false);
            return null;
        }
        List<String> terms = CoachLexemes.read(dated);
        if (terms.isEmpty() || terms.size() > 80) {
            route(Exit.NO_TERMS, false, false);
            return null;
        }
        boolean attempted = false;
        var ran = new AtomicBoolean();
        try {
            String id = securityUtils.getCurrentUserId();
            long epoch = access.epoch(id);
            access.requireTrainer(id);
            if (foreignPersona()) {
                route(Exit.NOT_PERMITTED, false, false);
                return List.of();
            }
            SemanticPlan plan = new SemanticPlan(2, terms, selected, last == null ? "UNKNOWN" : last.name(),
                period == null ? "TODAY" : period.name());
            attempted = true;
            List<Tool> tools = aiRestClient.post().uri("/coach-plan")
                .contentType(MediaType.APPLICATION_JSON).accept(MediaType.APPLICATION_JSON).body(plan)
                .exchange((request, response) -> {
                    ran.set(modelRan(request.getHeaders(), response.getHeaders()));
                    if (response.getStatusCode().value() != 200 || !ran.get()) return null;
                    byte[] body = response.getBody().readNBytes(MAX_BODY + 1);
                    return decode(body);
                });
            boolean current = access.sameEpoch(id, epoch);
            route(!current ? Exit.REVOKED : tools == null ? Exit.NO_RECEIPT : tools.isEmpty() ? Exit.REFUSED : Exit.ACCEPTED,
                true, ran.get());
            return current ? tools : List.of();
        } catch (RuntimeException failure) {
            refused(failure.getClass().getSimpleName());
            route(!attempted ? Exit.NOT_PERMITTED : failure instanceof PaidAiException ? Exit.NOT_SENT : Exit.FAILED,
                attempted, ran.get());
            return null;
        }
    }

    static List<Tool> decode(byte[] body) {
        if (body.length > MAX_BODY) return List.of();
        try {
            JsonNode envelope = JSON.readTree(body);
            JsonNode calls = envelope.path("toolCalls");
            if (!envelope.isObject() || envelope.size() != 2 || !envelope.path("version").isInt()
                || envelope.path("version").intValue() != 2 || !calls.isArray()
                || calls.isEmpty() || calls.size() > 3) return List.of();
            var result = new java.util.ArrayList<Tool>();
            for (JsonNode call : calls) {
                JsonNode args = call.path("arguments");
                if (!call.isObject() || call.size() != 2 || !args.isObject() || args.size() != 1
                    || !call.path("name").isTextual() || !args.path("period").isTextual()) return List.of();
                var subject = CoachIntent.Subject.of(call.get("name").textValue());
                String value = args.get("period").textValue();
                var period = "DEFAULT".equals(value) ? null : CoachIntent.When.of(value);
                if (subject == CoachIntent.Topic.UNKNOWN || (period != null && !subject.allows(period))
                    || !result.isEmpty() && result.contains(new Tool(subject, period))) return List.of();
                result.add(new Tool(subject, period));
            }
            return List.copyOf(result);
        } catch (IOException | RuntimeException invalid) {
            return List.of();
        }
    }

    private String ask(Plan plan) {
        return aiRestClient.post().uri("/coach-plan")
            .contentType(MediaType.APPLICATION_JSON).accept(MediaType.APPLICATION_JSON)
            .body(plan)
            .exchange((request, response) -> {
                int status = response.getStatusCode().value();
                if (status != HttpStatus.OK.value()) {
                    return refused("STATUS_" + status);
                }
                if (!modelRan(request.getHeaders(), response.getHeaders())) {
                    return refused("RECEIPT");
                }
                byte[] body = response.getBody().readNBytes(MAX_BODY + 1);
                return body.length > MAX_BODY ? refused("SIZE") : chosen(JSON.readTree(body), plan.candidates());
            });
    }

    /** 이번 예약으로 모델을 실제로 불렀다는 영수증이 있어야 AI 가 고른 것이다. 금액 정산은 인터셉터가 따로 한다. */
    private static boolean modelRan(HttpHeaders sent, HttpHeaders received) {
        List<String> reservation = sent.get(PaidAiInterceptor.RESERVATION_ID_HEADER);
        return reservation != null && reservation.equals(received.get(PaidAiInterceptor.RESERVATION_ID_HEADER))
            && List.of("SETTLED").equals(received.get("X-Fitcore-Usage"));
    }

    /** 후보 하나를 인자 없이 한 번 부른 응답과 정확히 같을 때만 받는다. 돌려주는 값도 받은 글자가 아니라 후보다. */
    private static String chosen(JsonNode answer, List<String> candidates) throws IOException {
        for (String tool : candidates) {
            if (JSON.readTree("{\"version\":%d,\"toolCalls\":[{\"name\":\"%s\",\"arguments\":{}}]}"
                .formatted(VERSION, tool)).equals(answer)) {
                return tool;
            }
        }
        return refused("NO_TOOL");
    }

    private static String refused(String reason) {
        log.info("event=coach_plan_unavailable reason={}", reason);
        return null;
    }
}
