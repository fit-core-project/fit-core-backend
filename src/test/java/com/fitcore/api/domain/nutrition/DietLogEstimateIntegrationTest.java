package com.fitcore.api.domain.nutrition;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fitcore.api.domain.trainer.privacy.AiQualityHook;
import com.fitcore.api.global.common.util.SecurityUtils;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.convention.TestBean;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.client.RestClient;

import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Real controllers, validation, JSON conversion and Flyway schema on H2; only the AI transport is synthetic. */
@SpringBootTest
@AutoConfigureMockMvc(addFilters = false)
@ActiveProfiles("test")
class DietLogEstimateIntegrationTest {
    private static MockRestServiceServer ai;

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private ObjectMapper objectMapper;
    @Autowired
    private JdbcTemplate jdbc;

    @TestBean
    private RestClient aiRestClient;
    @MockitoBean
    private SecurityUtils securityUtils;
    @MockitoBean
    private AiQualityHook quality;

    private String userId;

    static RestClient aiRestClient() {
        RestClient.Builder builder = RestClient.builder().baseUrl("http://ai.test/api/ai");
        ai = MockRestServiceServer.bindTo(builder).build();
        return builder.build();
    }

    @BeforeEach
    void setUp() {
        ai.reset();
        userId = UUID.randomUUID().toString();
        when(securityUtils.getCurrentUserId()).thenReturn(userId);
    }

    @Test
    void parsedEstimateKeepsItsSourceUntilTheMemberEditsIt() throws Exception {
        ai.expect(requestTo("http://ai.test/api/ai/parse-diet")).andRespond(withSuccess("""
            {"items":[{"food_name":"참치김치찌개","amount":300,"unit":"g","kcal":230,"protein_g":18,"carbs_g":9,
              "fat_g":13,"source":"db_estimate","reference":{"publisher":"synthetic publisher","published":"2026-01-02",
              "food_id":"D-000123","basis_unit":"100g","other_basis_differs":true,"recipe_known":false,
              "food_name":"SECRET","debug":"SECRET"}}]}
            """, MediaType.APPLICATION_JSON));
        JsonNode parsed = objectMapper.readTree(mockMvc.perform(post("/api/ai/parse-diet")
                .contentType(MediaType.APPLICATION_JSON).content("{\"text\":\"참치김치찌개 300g\"}"))
            .andExpect(status().isOk())
            .andReturn().getResponse().getContentAsByteArray()).path("items").get(0);
        ai.verify();
        assertThat(parsed.path("source").asText()).isEqualTo("db_estimate");
        assertThat(parsed.path("reference")).isEqualTo(objectMapper.readTree("""
            {"publisher":"synthetic publisher","published":"2026-01-02","food_id":"D-000123","basis_unit":"100g",
             "other_basis_differs":true,"recipe_known":false}"""));

        // A client that echoes the reference back is accepted, but nothing of it is stored or returned.
        String request = objectMapper.writeValueAsString(new Object[]{Map.of(
            "logDate", "2026-12-29", "foodName", parsed.path("food_name").asText(), "amountG", parsed.path("amount"),
            "kcal", parsed.path("kcal"), "proteinG", parsed.path("protein_g"), "carbsG", parsed.path("carbs_g"),
            "fatG", parsed.path("fat_g"), "source", parsed.path("source").asText(),
            "reference", parsed.path("reference"))});
        JsonNode saved = save(request);
        // 4·4·9 would give 225
        assertThat(saved.path("kcal").asInt()).isEqualTo(230);
        assertThat(saved.path("source").asText()).isEqualTo("db_estimate");
        assertThat(saved.has("reference")).isFalse();
        assertThat(jdbc.queryForMap("SELECT * FROM diet_logs WHERE user_id = ?", userId))
            .containsEntry("source", "db_estimate").containsEntry("kcal", 230)
            .containsEntry("food_name", "참치김치찌개").doesNotContainKeys("reference", "publisher", "food_id")
            .doesNotContainValue("synthetic publisher").doesNotContainValue("D-000123").doesNotContainValue("100g");

        mockMvc.perform(get("/api/diet-logs/summary").param("date", "2026-12-29"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.totalKcal").value(230))
            .andExpect(jsonPath("$.items[0].source").value("db_estimate"))
            .andExpect(jsonPath("$.items[0].reference").doesNotExist());

        mockMvc.perform(put("/api/diet-logs/{id}", saved.path("id").asText()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"foodName\":\"참치김치찌개\",\"kcal\":250}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.source").value("manual"))
            .andExpect(jsonPath("$.kcal").value(250));
        assertThat(source()).isEqualTo("manual");
    }

    @ParameterizedTest
    @CsvSource(value = {
        // 20*4 + 30*4 + 10*9 = 290
        "db_estimate, 310,  310", "db_estimate, 0,    290", "db_estimate, null, 290",
        "db,          310,  310", "db,          0,    0",   "db,          null, 290",
        "manual,      310,  310", "manual,      0,    0",   "manual,      null, 290",
        "ai,          310,  290", "ai,          0,    290", "ai,          null, 290"
    })
    void eachSourceStoresItsOwnCalories(String source, String kcal, int stored) throws Exception {
        JsonNode saved = save("""
            [{"logDate":"2026-12-29","foodName":"test","source":"%s","kcal":%s,"proteinG":20,"carbsG":30,"fatG":10}]
            """.formatted(source, kcal));

        assertThat(saved.path("kcal").asInt()).isEqualTo(stored);
        assertThat(source()).isEqualTo(source);
        mockMvc.perform(get("/api/diet-logs/daily-summary").param("from", "2026-12-29").param("to", "2026-12-29"))
            .andExpect(status().isOk()).andExpect(jsonPath("$[0].totalKcal").value(stored));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "\"source\":\"DB_ESTIMATE\",\"kcal\":300", "\"source\":\"db_estimated\",\"kcal\":300",
        "\"source\":\"db_estimate \",\"kcal\":300", "\"source\":\"db-estimate\",\"kcal\":300",
        "\"source\":\"db_estimate\",\"kcal\":-1", "\"source\":\"db_estimate\",\"kcal\":5001",
        "\"source\":\"db_estimate\",\"kcal\":0", "\"source\":\"db_estimate\""
    })
    void invalidEstimatesAreRejectedWithoutSavingTheBatch(String fields) throws Exception {
        mockMvc.perform(post("/api/diet-logs").contentType(MediaType.APPLICATION_JSON).content("""
                [{"logDate":"2026-12-29","foodName":"valid","source":"db_estimate","kcal":300},
                 {"logDate":"2026-12-29","foodName":"invalid",%s}]
                """.formatted(fields)))
            .andExpect(status().isBadRequest());

        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM diet_logs WHERE user_id = ?", Integer.class, userId))
            .isZero();
    }

    private JsonNode save(String body) throws Exception {
        return objectMapper.readTree(mockMvc.perform(post("/api/diet-logs")
                .contentType(MediaType.APPLICATION_JSON).content(body))
            .andExpect(status().isCreated())
            .andReturn().getResponse().getContentAsByteArray()).get(0);
    }

    private String source() {
        return jdbc.queryForObject("SELECT source FROM diet_logs WHERE user_id = ?", String.class, userId);
    }
}
