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

    @Test
    void knownReferenceFieldsReachTheClientWithTheirValues() throws Exception {
        String reference = """
            {"food_name":"김치찌개","unit":"g","source":"db","amount":1,"amount_g":100,"kcal":56.5,"protein_g":4.1,
             "carbs_g":3,"fat_g":0,"sugar_g":1.2,"fiber_g":0.1,"sodium_mg":300}""";

        assertThat(item(reference).path("reference")).isEqualTo(json.readTree(reference));
    }

    @Test
    void unknownReferenceFieldsAreRemovedAndTheRestOfTheResponseIsKept() throws Exception {
        JsonNode body = json.readTree(parseDiet("""
            {"items":[
              {"food_name":"참치김치찌개","source":"db_estimate","amount":1,"unit":"인분","kcal":230.5,"protein_g":18,
               "carbs_g":9.1,"fat_g":13,"reference":{"food_name":"김치찌개","kcal":56,"prompt":"SECRET",
               "row":{"user_id":"SECRET"},"candidates":["SECRET"]}},
              {"food_name":"밥","source":"db","kcal":300}],
             "status":"success"}"""));

        assertThat(body).isEqualTo(json.readTree("""
            {"items":[
              {"food_name":"참치김치찌개","source":"db_estimate","amount":1,"unit":"인분","kcal":230.5,"protein_g":18,
               "carbs_g":9.1,"fat_g":13,"reference":{"food_name":"김치찌개","kcal":56}},
              {"food_name":"밥","source":"db","kcal":300}],
             "status":"success"}"""));
    }

    @Test
    void nullOrBlankKnownFieldsAreOmitted() throws Exception {
        assertThat(item("{\"food_name\":\"김치찌개\",\"unit\":\" \",\"kcal\":null}").path("reference"))
            .isEqualTo(json.readTree("{\"food_name\":\"김치찌개\"}"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"null", "\"SECRET\"", "7", "[]", "[{\"food_name\":\"SECRET\"}]", "{}",
        "{\"prompt\":\"SECRET\"}", "{\"food_name\":{\"nested\":\"SECRET\"}}", "{\"food_name\":7,\"kcal\":56}",
        "{\"food_name\":\"김치찌개\",\"kcal\":\"SECRET\"}", "{\"food_name\":\"김치찌개\",\"kcal\":-1}",
        "{\"food_name\":\"김치찌개\",\"kcal\":1e400}", "{\"food_name\":\"김치찌개\",\"amount_g\":[\"SECRET\"]}"})
    void malformedReferenceIsRemovedWithoutLosingTheParsedFood(String reference) throws Exception {
        assertThat(item(reference)).isEqualTo(json.readTree(
            "{\"food_name\":\"참치김치찌개\",\"source\":\"db_estimate\",\"kcal\":230}"));
    }

    @Test
    void referenceTextIsBounded() throws Exception {
        assertThat(item("{\"food_name\":\"" + "a".repeat(255) + "\"}").has("reference")).isTrue();
        assertThat(item("{\"food_name\":\"" + "a".repeat(256) + "\"}").has("reference")).isFalse();
    }

    @Test
    void escapedOrRepeatedReferenceKeysCannotBypassTheFilter() throws Exception {
        assertThat(parseDiet("{\"items\":[{\"food_name\":\"rice\",\"\\u0072eference\":{\"prompt\":\"SECRET\"}}]}"))
            .isEqualTo("{\"items\":[{\"food_name\":\"rice\"}]}");
        assertThat(json.readTree(parseDiet("{\"items\":[{\"food_name\":\"rice\",\"reference\":{\"kcal\":1},"
            + "\"reference\":{\"prompt\":\"SECRET\"}}]}")).path("fallback_reason").asText())
            .isEqualTo("ai_schema_mismatch");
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
