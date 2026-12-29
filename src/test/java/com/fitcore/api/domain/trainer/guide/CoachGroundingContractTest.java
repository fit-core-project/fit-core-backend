package com.fitcore.api.domain.trainer.guide;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fitcore.api.domain.trainer.guide.CoachGuide.Role;

/** AI 서버와 함께 쓰는 grounding-v4.json 이 이 서버의 공개 안내와 같고, 문구에 수치나 주소가 없는지 본다. */
class CoachGroundingContractTest {
    private JsonNode contract;

    @BeforeEach
    void setUp() throws Exception {
        try (var file = getClass().getResourceAsStream("/grounding-v4.json")) {
            contract = JsonMapper.builder().build().readTree(file);
        }
    }

    @Test
    void theGuideListIsExactlyThePublicTrainerGuides() {
        Map<String, String> published = new HashMap<>();
        CoachGuides.visible(Role.TRAINER, feature -> true).forEach(guide -> {
            published.put(guide.id(), guide.title());
            assertThat(guide.source()).isEqualTo("/trainer/help#guide-" + guide.id());
        });
        Map<String, String> agreed = new HashMap<>();
        contract.path("guides").properties().forEach(guide -> agreed.put(guide.getKey(), guide.getValue().textValue()));

        assertThat(agreed).isEqualTo(published);
    }

    @Test
    void theWordingCarriesNoDigitsOrIdentifiers() {
        assertThat(contract.path("nouns").size()).isEqualTo(14);
        for (String part : List.of("prefix", "nouns", "suffix", "closing")) {
            assertThat(contract.path(part)).as(part).isNotEmpty();
            assertThat(contract.path(part).toString()).as(part).doesNotContainPattern("[0-9@/%]");
        }
    }
}
