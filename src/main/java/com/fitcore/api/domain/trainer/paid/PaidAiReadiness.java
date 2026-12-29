package com.fitcore.api.domain.trainer.paid;

import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.HttpComponentsClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectReader;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.IntNode;
import com.fitcore.api.domain.trainer.cost.PrepaidMode;
import com.fitcore.api.global.config.RestClientConfig;

/**
 * 실제 선불일 때 AI 서버에 지금 유료 요청을 받을 수 있는지 묻는다. 한 번만 묻고, 확실한 200 응답이 아니면 모두 준비되지
 * 않은 것으로 본다. 이 경로가 없는 예전 AI 서버(404)도 마찬가지다. 건너뛰는 설정은 없다.
 */
@Slf4j
@Component
class PaidAiReadiness {
    /** 연결부터 본문까지 모두 합친 시간. 소켓 제한만으로는 조금씩 보내는 응답을 끊지 못한다. */
    static final Duration DEADLINE = Duration.ofSeconds(3);
    static final int MAX_BODY = 4096;
    @Value("${fit.trainer.help.semantic-enabled:false}")
    private boolean semanticEnabled;
    /** 계획 v3. 켜져 있으면 semantic-enabled 와 상관없이 v2 와 v3 를 모두 확인한다. */
    @Value("${fit.trainer.help.first-enabled:false}")
    private boolean firstEnabled;

    static final String COACH_PLAN_HEADER = "X-Fitcore-Coach-Plan";
    private static final IntNode COACH_PLAN_VERSION = IntNode.valueOf(1);

    private static final ObjectReader JSON = JsonMapper.builder().build().reader()
        .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS, DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);
    /** 외부 모델을 쓰는 경로가 있는 기능만 안다. */
    private static final List<PaidAiFeature> PAID_FEATURES = Arrays.stream(PaidAiRoute.values())
        .filter(PaidAiRoute::external).map(PaidAiRoute::costFeature).distinct().sorted().toList();

    private final PrepaidMode mode;
    private final RestClient client;

    @Autowired
    PaidAiReadiness(Environment environment, @Value("${ai.server.url}") String url,
                    HttpComponentsClientHttpRequestFactory aiRequestFactory) {
        this(PrepaidMode.read(environment), url, aiRequestFactory);
    }

    /** aiRestClient 를 쓰지 않는다. 그쪽 인터셉터는 유료 POST 만 보내고 /api/ai 아래만 부른다. */
    PaidAiReadiness(PrepaidMode mode, String url, HttpComponentsClientHttpRequestFactory aiRequestFactory) {
        this.mode = mode;
        this.client = RestClient.builder().baseUrl(RestClientConfig.aiRoot(url)).requestFactory(aiRequestFactory).build();
    }

    /** 선불이 아니거나 외부 모델을 부르지 않는 경로는 묻지 않는다. */
    boolean appliesTo(PaidAiRoute route) {
        return mode != PrepaidMode.OFF && route.external();
    }

    /** 예외를 던지지 않는다. */
    PaidAiReady ask(String internalToken) {
        return ask(internalToken, false);
    }

    /**
     * 도구 선택 경로(COACH_PLAN)가 있는지까지 묻는다. 그 경로가 없는 AI 서버는 coachPlanVersion 없이 답하므로 준비되지 않은
     * 것이다. 확인한 버전은 결과에 담지 않는다. 예외를 던지지 않는다.
     */
    PaidAiReady askCoachPlan(String internalToken) {
        return ask(internalToken, true);
    }

    private PaidAiReady ask(String internalToken, boolean coachPlan) {
        if (mode != PrepaidMode.OPEN) {
            return PaidAiReady.NO;
        }
        FutureTask<PaidAiReady> call = new FutureTask<>(() -> request(internalToken, coachPlan));
        try {
            Thread.ofVirtual().name("ai-readiness").start(call);
            return call.get(DEADLINE.toMillis(), TimeUnit.MILLISECONDS);
        } catch (ExecutionException e) {
            // 예외 메시지에는 주소가 섞일 수 있어 종류만 남긴다.
            return refused(e.getCause().getClass().getSimpleName());
        } catch (TimeoutException e) {
            return refused("DEADLINE");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return refused("INTERRUPTED");
        } finally {
            call.cancel(true); // 끝나지 않은 요청은 연결까지 끊는다.
        }
    }

    private PaidAiReady request(String internalToken, boolean coachPlan) {
        return client.get().uri(RestClientConfig.PAID_READINESS_PATH)
            .accept(MediaType.APPLICATION_JSON)
            .headers(headers -> {
                headers.set(PaidAiInterceptor.INTERNAL_TOKEN_HEADER, internalToken);
                if (coachPlan) {
                    headers.set(COACH_PLAN_HEADER, COACH_PLAN_VERSION.asText());
                }
            })
            .exchange((request, response) -> {
                int status = response.getStatusCode().value();
                if (status != HttpStatus.OK.value()) {
                    return refused("STATUS_" + status);
                }
                if (coachPlan && (semanticEnabled || firstEnabled) && !List.of("1").equals(
                        response.getHeaders().get("X-Fitcore-Coach-Plan-V2"))) {
                    return refused("SEMANTIC_VERSION");
                }
                if (coachPlan && firstEnabled && !List.of("1").equals(
                        response.getHeaders().get("X-Fitcore-Coach-Plan-V3"))) {
                    return refused("FIRST_VERSION");
                }
                byte[] body = response.getBody().readNBytes(MAX_BODY + 1);
                return body.length > MAX_BODY ? refused("SIZE") : read(body, coachPlan);
            });
    }

    private static PaidAiReady read(byte[] body, boolean coachPlan) throws IOException {
        JsonNode answer = JSON.readTree(body);
        JsonNode paidReady = answer.path("paidReady");
        JsonNode features = answer.path("readyFeatures");
        if (!paidReady.isBoolean() || !features.isArray()) {
            return refused("FORMAT");
        }
        for (JsonNode feature : features) {
            if (!feature.isTextual()) {
                return refused("FORMAT");
            }
        }
        // 정수 1 만 받는다. "1" 이나 1.0 은 받지 않는다.
        if (coachPlan && !COACH_PLAN_VERSION.equals(answer.path("coachPlanVersion"))) {
            return refused("COACH_PLAN");
        }
        List<PaidAiFeature> ready = PAID_FEATURES.stream()
            .filter(known -> features.valueStream().anyMatch(name -> known.name().equals(name.textValue()))).toList();
        return paidReady.booleanValue() && !ready.isEmpty() ? new PaidAiReady(true, ready) : refused("NOT_READY");
    }

    private static PaidAiReady refused(String reason) {
        log.warn("event=paid_ai_not_ready reason={}", reason);
        return PaidAiReady.NO;
    }
}
