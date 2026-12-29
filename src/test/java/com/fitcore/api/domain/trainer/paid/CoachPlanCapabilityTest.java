package com.fitcore.api.domain.trainer.paid;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.InOrder;
import org.springframework.http.HttpMethod;
import org.springframework.http.client.HttpComponentsClientHttpRequestFactory;
import org.springframework.mock.http.client.MockClientHttpRequest;
import org.springframework.mock.http.client.MockClientHttpResponse;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fitcore.api.domain.trainer.account.TrainerAccess;
import com.fitcore.api.domain.trainer.cost.PrepaidMode;
import com.fitcore.api.global.common.util.SecurityUtils;

/** 도구 선택 경로만 따로 묻고, 다른 경로와 화면에 보이는 응답은 그대로인지 본다. 네트워크는 쓰지 않는다. */
class CoachPlanCapabilityTest {
    private static final String TOKEN = "synthetic-internal-token-0123456789";
    private static final PaidAiReady WORKOUT = new PaidAiReady(true, List.of(PaidAiFeature.WORKOUT));

    private final SecurityUtils securityUtils = mock(SecurityUtils.class);
    private final TrainerAccess access = mock(TrainerAccess.class);
    private final PaidAiLedger ledger = mock(PaidAiLedger.class);
    private final PaidAiReadiness readiness = mock(PaidAiReadiness.class);
    private final HttpComponentsClientHttpRequestFactory factory = mock(HttpComponentsClientHttpRequestFactory.class);

    @BeforeEach
    void setUp() {
        when(securityUtils.getCurrentUserId()).thenReturn("user");
        when(access.epoch("user")).thenReturn(7L);
        when(access.sameEpoch("user", 7L)).thenReturn(true);
        when(ledger.configured()).thenReturn(true);
        when(ledger.reserve(any(), any())).thenReturn(true);
    }

    @AfterEach
    void cleanUp() {
        RequestContextHolder.resetRequestAttributes();
    }

    @Test
    void onlyTheProbeCarriesTheHeaderAndTheVersionNeverLeavesTheBackend() throws Exception {
        PaidAiReadiness real = new PaidAiReadiness(PrepaidMode.OPEN, "http://ai.test", factory);

        MockClientHttpRequest ordinary = nextRequest();
        PaidAiReady answer = real.ask(TOKEN);
        assertThat(ordinary.getHeaders().headerNames()).noneMatch("X-Fitcore-Coach-Plan"::equalsIgnoreCase);

        MockClientHttpRequest probe = nextRequest();
        assertThat(real.askCoachPlan(TOKEN)).isEqualTo(answer).isEqualTo(WORKOUT);
        assertThat(probe.getHeaders().get("X-Fitcore-Coach-Plan")).containsExactly("1");

        // GET /api/v1/ai/readiness 의 본문
        assertThat(JsonMapper.builder().build().writeValueAsString(answer))
            .isEqualTo("{\"paidReady\":true,\"readyFeatures\":[\"WORKOUT\"]}");
    }

    @ParameterizedTest
    @EnumSource(value = PrepaidMode.class, names = {"OFF", "CLOSED"})
    void withoutWorkingPrepaidTheRouteIsClosedAndTheHostIsNotAsked(PrepaidMode mode) {
        PaidAiGate gate = gate(new PaidAiReadiness(mode, "http://ai.test", factory));

        assertNotReady(gate);

        verifyNoInteractions(factory);
        verify(ledger, never()).reserve(any(), any());
        if (mode == PrepaidMode.OFF) {
            // 선불이 아닌 서버의 다른 경로는 전처럼 묻지 않고 통과한다.
            assertThat(gate.reserveCall(PaidAiRoute.PARSE_LOG)).isEqualTo(TOKEN);
            verifyNoInteractions(factory);
        }
    }

    @Test
    void anOrdinaryYesForWorkoutDoesNotOpenTheRouteEvenInTheSameRequest() {
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(new MockHttpServletRequest()));
        when(readiness.appliesTo(any())).thenReturn(true);
        when(readiness.ask(TOKEN)).thenReturn(WORKOUT);
        when(readiness.askCoachPlan(TOKEN)).thenReturn(PaidAiReady.NO);
        PaidAiGate gate = gate(readiness);

        gate.requireReady(PaidAiRoute.PARSE_LOG);
        assertNotReady(gate);

        verify(ledger, never()).reserve(any(), any());
    }

    @Test
    void theProbeComesBeforeTheCountAndOtherRoutesNeverUseIt() {
        when(readiness.askCoachPlan(TOKEN)).thenReturn(WORKOUT);
        PaidAiGate gate = gate(readiness);

        assertThat(gate.reserveCall(PaidAiRoute.COACH_PLAN)).isEqualTo(TOKEN);
        InOrder order = inOrder(readiness, ledger);
        order.verify(readiness).askCoachPlan(TOKEN);
        order.verify(ledger).reserve("user", PaidAiRoute.COACH_PLAN.features());
        verify(readiness, never()).ask(any());

        when(readiness.appliesTo(any())).thenReturn(true);
        when(readiness.ask(TOKEN)).thenReturn(new PaidAiReady(true, List.of(PaidAiFeature.values())));
        for (PaidAiRoute route : PaidAiRoute.values()) {
            if (route != PaidAiRoute.COACH_PLAN && route.external()) {
                gate.reserveCall(route);
            }
        }
        gate.readiness();
        verify(readiness, times(1)).askCoachPlan(any());
    }

    private void assertNotReady(PaidAiGate gate) {
        assertThatThrownBy(() -> gate.reserveCall(PaidAiRoute.COACH_PLAN))
            .isInstanceOfSatisfying(PaidAiException.class, e -> assertThat(e.getCode()).isEqualTo("AI_NOT_READY"));
    }

    private PaidAiGate gate(PaidAiReadiness source) {
        return new PaidAiGate(securityUtils, access, ledger, source, mock(PaidAiCredits.class), TOKEN, true);
    }

    private MockClientHttpRequest nextRequest() throws Exception {
        var request = new MockClientHttpRequest(HttpMethod.GET,
            URI.create("http://ai.test/internal/ai/paid-readiness"));
        request.setResponse(new MockClientHttpResponse(
            "{\"paidReady\":true,\"readyFeatures\":[\"WORKOUT\"],\"coachPlanVersion\":1}"
                .getBytes(StandardCharsets.UTF_8), 200));
        when(factory.createRequest(URI.create("http://ai.test/internal/ai/paid-readiness"), HttpMethod.GET))
            .thenReturn(request);
        return request;
    }
}
