package com.fitcore.api.domain.trainer.paid;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.http.HttpMethod;
import org.springframework.http.client.HttpComponentsClientHttpRequestFactory;
import org.springframework.mock.http.client.MockClientHttpRequest;
import org.springframework.mock.http.client.MockClientHttpResponse;
import org.springframework.test.util.ReflectionTestUtils;

import com.fitcore.api.domain.trainer.cost.PrepaidMode;

/** 계획 v3 를 켰을 때만 V3 헤더까지 확인하는지 본다. 네트워크는 쓰지 않는다. */
class CoachFirstReadinessTest {
    private static final String TOKEN = "synthetic-internal-token-0123456789";
    private static final String V2 = "X-Fitcore-Coach-Plan-V2";
    private static final String V3 = "X-Fitcore-Coach-Plan-V3";

    private final HttpComponentsClientHttpRequestFactory factory = mock(HttpComponentsClientHttpRequestFactory.class);
    private final PaidAiReadiness readiness = new PaidAiReadiness(PrepaidMode.OPEN, "http://ai.test", factory);

    /** semantic, first, V2 헤더, V3 헤더, 준비됨 */
    @ParameterizedTest
    @CsvSource({
        "false, false, , , true", "true, false, 1, , true", "true, false, , 1, false",
        "false, true, 1, 1, true", "true, true, 1, 1, true",
        "false, true, , , false", "false, true, 1, , false", "false, true, , 1, false",
        "false, true, 1, 2, false", "false, true, 1, true, false", "false, true, 1, '1, 1', false", "false, true, 2, 1, false"
    })
    void v3IsRequiredOnTopOfV2OnlyWhenTheFirstPlannerIsOn(boolean semantic, boolean first, String v2, String v3,
                                                          boolean ready) throws Exception {
        MockClientHttpRequest probe = answer(v2, v3);
        ReflectionTestUtils.setField(readiness, "semanticEnabled", semantic);
        ReflectionTestUtils.setField(readiness, "firstEnabled", first);

        assertThat(readiness.askCoachPlan(TOKEN).covers(PaidAiRoute.COACH_PLAN)).isEqualTo(ready);

        assertThat(probe.getHeaders().get("X-Fitcore-Coach-Plan")).containsExactly("1");
        assertThat(probe.getHeaders().get(V3)).isNull();
    }

    @Test
    void aRepeatedHeaderIsNotReadyAndOtherRoutesNeverNeedIt() throws Exception {
        ReflectionTestUtils.setField(readiness, "firstEnabled", true);
        MockClientHttpResponse twice = response("1", "1");
        twice.getHeaders().add(V3, "1");
        answer(twice);
        assertThat(readiness.askCoachPlan(TOKEN)).isEqualTo(PaidAiReady.NO);

        answer(null, null);
        assertThat(readiness.ask(TOKEN)).isEqualTo(new PaidAiReady(true, List.of(PaidAiFeature.WORKOUT)));
    }

    @Test
    void theSwitchIsOffByDefault() {
        ApplicationContextRunner runner = new ApplicationContextRunner().withUserConfiguration(PaidAiReadiness.class)
            .withBean(HttpComponentsClientHttpRequestFactory.class, () -> factory)
            .withPropertyValues("ai.server.url=http://ai.test");
        runner.run(ctx -> assertThat(ReflectionTestUtils.getField(ctx.getBean(PaidAiReadiness.class), "firstEnabled"))
            .isEqualTo(false));
        runner.withPropertyValues("fit.trainer.help.first-enabled=true").run(ctx -> assertThat(
            ReflectionTestUtils.getField(ctx.getBean(PaidAiReadiness.class), "firstEnabled")).isEqualTo(true));
    }

    private MockClientHttpRequest answer(String v2, String v3) throws Exception {
        return answer(response(v2, v3));
    }

    private MockClientHttpRequest answer(MockClientHttpResponse response) throws Exception {
        MockClientHttpRequest request = new MockClientHttpRequest();
        request.setResponse(response);
        when(factory.createRequest(any(), any(HttpMethod.class))).thenReturn(request);
        return request;
    }

    private static MockClientHttpResponse response(String v2, String v3) {
        MockClientHttpResponse response = new MockClientHttpResponse(
            "{\"paidReady\":true,\"readyFeatures\":[\"WORKOUT\"],\"coachPlanVersion\":1}".getBytes(StandardCharsets.UTF_8), 200);
        if (v2 != null) response.getHeaders().set(V2, v2);
        if (v3 != null) response.getHeaders().set(V3, v3);
        return response;
    }
}
