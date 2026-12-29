package com.fitcore.api.domain.ai.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fitcore.api.domain.routine.service.RoutineService;
import com.fitcore.api.domain.trainer.privacy.AiQualityHook;
import com.fitcore.api.global.common.util.SecurityUtils;
import com.fitcore.api.infrastructure.ai.fallback.AiFallbackResponseFactory;

class DietReferenceTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void responseWithoutReferenceIsRelayedByteForByte() {
        String body = "{ \"items\" : [ {\"food_name\":\"\\ubc25\", \"source\":\"db_estimate\", \"kcal\":300.50,"
            + " \"extra\":{\"a\":1}} ],\n \"note\":null }";

        assertThat(parseDiet(body)).isEqualTo(body);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void allSixContractFieldsReachTheClientUnchanged(boolean otherBasisDiffers) throws Exception {
        String reference = """
            {"publisher":"synthetic publisher","published":"2026-01-02","food_id":"D-000123","basis_unit":"100g",
             "other_basis_differs":%s,"recipe_known":false}""".formatted(otherBasisDiffers);

        assertThat(item(reference).path("reference")).isEqualTo(json.readTree(reference));
    }

    @Test
    void unknownReferenceFieldsAreRemovedAndTheRestOfTheResponseIsKept() throws Exception {
        JsonNode body = json.readTree(parseDiet("""
            {"items":[
              {"food_name":"참치김치찌개","source":"db_estimate","amount":1,"unit":"인분","kcal":230.5,"protein_g":18,
               "carbs_g":9.1,"fat_g":13,"reference":{"publisher":"synthetic publisher","recipe_known":false,
               "food_name":"SECRET","source":"SECRET","unit":"SECRET","kcal":56,"amount_g":100,"Publisher":"SECRET",
               "foodId":"SECRET","row":{"publisher":"SECRET"},"candidates":["SECRET"]}},
              {"food_name":"밥","source":"db","kcal":300}],
             "status":"success"}"""));

        assertThat(body).isEqualTo(json.readTree("""
            {"items":[
              {"food_name":"참치김치찌개","source":"db_estimate","amount":1,"unit":"인분","kcal":230.5,"protein_g":18,
               "carbs_g":9.1,"fat_g":13,"reference":{"publisher":"synthetic publisher","recipe_known":false}},
              {"food_name":"밥","source":"db","kcal":300}],
             "status":"success"}"""));
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"publisher\":\"p\"}", "{\"published\":\"2026\"}", "{\"food_id\":\"D-1\"}",
        "{\"basis_unit\":\"100ml\"}", "{\"other_basis_differs\":false}", "{\"recipe_known\":false}"})
    void omittedFieldsStayOmittedInsteadOfGettingADefault(String reference) throws Exception {
        assertThat(item(reference).path("reference")).isEqualTo(json.readTree(reference));
    }

    @Test
    void nullOrBlankFieldsAreOmitted() throws Exception {
        assertThat(item("{\"publisher\":\"p\",\"published\":null,\"food_id\":\" \",\"other_basis_differs\":null,"
            + "\"recipe_known\":null}").path("reference")).isEqualTo(json.readTree("{\"publisher\":\"p\"}"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"null", "\"SECRET\"", "7", "[]", "[{\"publisher\":\"SECRET\"}]", "{}",
        "{\"prompt\":\"SECRET\"}", "{\"publisher\":{\"nested\":\"SECRET\"}}",
        "{\"publisher\":\"p\",\"published\":2026}", "{\"publisher\":\"p\",\"food_id\":123}",
        "{\"publisher\":\"p\",\"basis_unit\":[\"SECRET\"]}", "{\"publisher\":\"p\",\"other_basis_differs\":\"SECRET\"}",
        "{\"publisher\":\"p\",\"other_basis_differs\":0}", "{\"publisher\":\"p\",\"recipe_known\":true}",
        "{\"publisher\":\"p\",\"recipe_known\":\"false\"}", "{\"publisher\":\"p\",\"recipe_known\":0}"})
    void malformedReferenceIsRemovedWithoutLosingTheParsedFood(String reference) throws Exception {
        assertThat(item(reference)).isEqualTo(json.readTree(
            "{\"food_name\":\"참치김치찌개\",\"source\":\"db_estimate\",\"kcal\":230}"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"source\":\"db\",", "\"source\":\"ai\",", "\"source\":\"manual\",",
        "\"source\":\"DB_ESTIMATE\",", "\"source\":null,", ""})
    void onlyEstimatesCarryAReference(String source) throws Exception {
        assertThat(json.readTree(parseDiet("{\"items\":[{" + source + "\"food_name\":\"rice\","
            + "\"reference\":{\"publisher\":\"SECRET\",\"recipe_known\":false}}]}")))
            .isEqualTo(json.readTree("{\"items\":[{" + source + "\"food_name\":\"rice\"}]}"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"publisher", "published", "food_id", "basis_unit"})
    void referenceTextIsBounded(String field) throws Exception {
        assertThat(item("{\"" + field + "\":\"" + "a".repeat(255) + "\"}").has("reference")).isTrue();
        assertThat(item("{\"" + field + "\":\"" + "a".repeat(256) + "\"}").has("reference")).isFalse();
    }

    @Test
    void escapedOrRepeatedReferenceKeysCannotBypassTheFilter() throws Exception {
        assertThat(parseDiet("{\"items\":[{\"food_name\":\"rice\",\"source\":\"db_estimate\","
            + "\"\\u0072eference\":{\"prompt\":\"SECRET\"}}]}"))
            .isEqualTo("{\"items\":[{\"food_name\":\"rice\",\"source\":\"db_estimate\"}]}");
        assertThat(json.readTree(parseDiet("{\"items\":[{\"food_name\":\"rice\",\"source\":\"db_estimate\","
            + "\"reference\":{\"publisher\":\"p\"},\"reference\":{\"prompt\":\"SECRET\"}}]}"))
            .path("fallback_reason").asText()).isEqualTo("ai_schema_mismatch");
    }

    private JsonNode item(String reference) throws Exception {
        String body = parseDiet("{\"items\":[{\"food_name\":\"참치김치찌개\",\"source\":\"db_estimate\",\"kcal\":230,"
            + "\"reference\":" + reference + "}]}");
        assertThat(body).doesNotContain("SECRET", "fallback");
        return json.readTree(body).path("items").get(0);
    }

    private String parseDiet(String aiResponse) {
        RestClient.Builder builder = RestClient.builder().baseUrl("http://ai.test/api/ai");
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo("http://ai.test/api/ai/parse-diet"))
            .andRespond(withSuccess(aiResponse, MediaType.APPLICATION_JSON));
        SecurityUtils security = mock(SecurityUtils.class);
        when(security.getCurrentUserId()).thenReturn("synthetic");
        var controller = new AiController(builder.build(), json, new AiFallbackResponseFactory(json),
            mock(RoutineService.class), security, mock(AiQualityHook.class));

        var response = controller.parseDiet("{\"text\":\"참치김치찌개 1인분\"}");

        server.verify();
        assertThat(response.getStatusCode().value()).isEqualTo(200);
        return response.getBody();
    }
}
