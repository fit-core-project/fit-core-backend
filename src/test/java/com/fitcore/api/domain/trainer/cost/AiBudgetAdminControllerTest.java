package com.fitcore.api.domain.trainer.cost;

import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import com.fitcore.api.domain.trainer.account.TrainerAccess;
import com.fitcore.api.global.common.util.SecurityUtils;
import com.fitcore.api.global.error.GlobalExceptionHandler;

/** 보안 필터 없이 컨트롤러가 스스로 권한과 no-store 를 지키는지 확인한다. */
class AiBudgetAdminControllerTest {
    private final TrainerAccess access = mock(TrainerAccess.class);
    private final AiBudgetService budget = mock(AiBudgetService.class);
    private final SecurityUtils securityUtils = mock(SecurityUtils.class);
    private final MockMvc mockMvc = MockMvcBuilders
        .standaloneSetup(new AiBudgetAdminController(securityUtils, access, budget))
        .setControllerAdvice(new GlobalExceptionHandler())
        .build();

    @BeforeEach
    void signIn() {
        when(securityUtils.getCurrentUserId()).thenReturn("someone");
    }

    @Test
    void ledgerIsNotReadBeforeTheOwnerCheck() throws Exception {
        doThrow(new IllegalStateException("denied")).when(access).requireAdmin("someone");

        mockMvc.perform(get("/api/admin/ai-budget"))
            .andExpect(status().isInternalServerError())
            .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"));

        verifyNoInteractions(budget);
    }

    @Test
    void ledgerFailureIsReportedWithoutCaching() throws Exception {
        when(budget.adminView()).thenThrow(new AiBudgetException(BudgetBlock.LEDGER_UNAVAILABLE));

        mockMvc.perform(get("/api/admin/ai-budget"))
            .andExpect(status().isServiceUnavailable())
            .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
            .andExpect(jsonPath("$.code").value("LEDGER_UNAVAILABLE"));

        verify(access).requireAdmin("someone");
    }
}
