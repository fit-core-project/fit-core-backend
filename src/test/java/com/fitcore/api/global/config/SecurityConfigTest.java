package com.fitcore.api.global.config;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fitcore.api.domain.routine.service.RoutineService;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import com.fitcore.api.domain.trainer.paid.AdmissionFixture;
import com.fitcore.api.domain.trainer.paid.PaidAiGate;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles({"local", "test"})
@TestPropertySource(properties = {
    "CORS_ALLOWED_ORIGINS=https://fit-core-demo.trycloudflare.com",
    "app.auth.demo-token-enabled=true",
    "ai.limits.user-per-minute=2",
    "app.auth.demo-token-admin-enabled=true"
})
class SecurityConfigTest {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private RoutineService routineService;
    @MockitoSpyBean
    private PaidAiGate paidAiGate;

    /** 위의 예전 데모 설정을 켜 두어도 데모 토큰은 어디에서도 로그인으로 인정되지 않는다. */
    @Test
    void demoTokenIsUnauthenticatedEverywhereEvenWithTheOldFlags() throws Exception {
        String bearer = "Bearer " + demoToken();
        for (String path : List.of("/api/workouts/recent", "/api/exercises/catalog", "/api/exercises/47/recent-record",
            "/api/admin/exercises", "/api/admin/audit-logs", "/api/dev/logs")) {
            mockMvc.perform(get(path).header(HttpHeaders.AUTHORIZATION, bearer)).andExpect(status().isUnauthorized());
        }
        mockMvc.perform(post("/api/v1/auth/set-link-mode").header(HttpHeaders.AUTHORIZATION, bearer))
            .andExpect(status().isUnauthorized());
    }

    @Test
    void springAuthoritiesNeverOpenAdminOrDevRoutes() throws Exception {
        for (String path : List.of("/api/dev/logs", "/api/dev/unmapped", "/api/admin/exercises",
            "/api/admin/audit-logs", "/api/admin/unmapped")) {
            mockMvc.perform(get(path)).andExpect(status().isUnauthorized());
            mockMvc.perform(get(path).with(user("member"))).andExpect(status().isForbidden());
            mockMvc.perform(get(path).with(user("legacy").roles("ADMIN", "MANAGER", "USER")))
                .andExpect(status().isForbidden());
        }
    }

    @Test
    void paidEndpointsShareAnAuthenticatedQuotaWithoutBlockingOtherUsers() throws Exception {
        org.mockito.Mockito.doNothing().when(paidAiGate).requireAccess();
        AdmissionFixture.admitWithoutCredits(paidAiGate);
        String payload = """
            {"timeAvailableMin":60,"targetMuscles":["chest"],"readinessLevel":"normal","goal":"strength"}
            """;
        for (int i = 0; i < 2; i++) {
            mockMvc.perform(post("/api/routines/generate").with(user("member-a"))
                .contentType(MediaType.APPLICATION_JSON).content(payload)).andExpect(status().isOk());
        }
        mockMvc.perform(post("/api/ai/supplement-chat").with(user("member-a"))
                .contentType(MediaType.APPLICATION_JSON).content(""))
            .andExpect(status().isTooManyRequests()).andExpect(header().exists("Retry-After"));
        mockMvc.perform(post("/api/routines/generate").with(user("member-b"))
                .contentType(MediaType.APPLICATION_JSON).content(payload)).andExpect(status().isOk());
        mockMvc.perform(get("/api/health").with(user("member-a"))).andExpect(status().isOk());
    }

    @Test
    void overlyLargeAiPayloadRejectedBeforeBinding() throws Exception {
        org.mockito.Mockito.doNothing().when(paidAiGate).requireAccess();
        AdmissionFixture.admitWithoutCredits(paidAiGate);
        mockMvc.perform(post("/api/routines/generate").with(user("large"))
                .contentType(MediaType.APPLICATION_JSON).content(" ".repeat(131073)))
            .andExpect(status().is(413));
    }

    private static String demoToken() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        Base64.Encoder encoder = Base64.getUrlEncoder().withoutPadding();
        String header = encoder.encodeToString(mapper.writeValueAsBytes(Map.of("alg", "none", "typ", "JWT")));
        String payload = encoder.encodeToString(
            mapper.writeValueAsBytes(Map.of(
                "sub", "interviewer.demo@fit-core.local",
                "auth", "ROLE_ADMIN",
                "profileImage", "",
                "iat", 1,
                "exp", 4_102_444_800L,
                "demo", true
            ))
        );
        return header + "." + payload + ".demo";
    }

    @Test
    void corsPreflightAllowsConfiguredExactOriginForRoutineGenerate() throws Exception {
        mockMvc.perform(options("/api/routines/generate")
                .header(HttpHeaders.ORIGIN, "https://fit-core-demo.trycloudflare.com")
                .header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, "POST")
                .header(HttpHeaders.ACCESS_CONTROL_REQUEST_HEADERS, "authorization,content-type"))
            .andExpect(status().isOk())
            .andExpect(header().string(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN, "https://fit-core-demo.trycloudflare.com"));
    }

    @Test
    void demoBearerTokenCannotReachPaidRoutineGeneration() throws Exception {
        mockMvc.perform(post("/api/routines/generate")
                .header(HttpHeaders.ORIGIN, "https://fit-core-demo.trycloudflare.com")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + demoToken())
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {
                      "targetSplitLabel": "upper",
                      "targetMuscles": ["chest"],
                      "readinessLevel": "normal",
                      "timeAvailableMin": 45,
                      "currentPainAreas": [],
                      "currentDoms": [],
                      "unavailableEquipment": [],
                      "goal": "hypertrophy",
                      "userNote": "demo"
                    }
                    """.getBytes(StandardCharsets.UTF_8)))
            .andExpect(status().isUnauthorized());
        org.mockito.Mockito.verifyNoInteractions(routineService);
    }
}
