package com.fitcore.api.acceptance;

import java.util.ArrayList;
import java.util.List;

import com.fasterxml.jackson.databind.JsonNode;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.test.context.TestPropertySource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** The seeded sandbox seen through the care screens: the owner's own trainer token, the real filters and committed rows. */
@TestPropertySource(properties = {
    "fit.trainer.help.enabled=true", "fit.trainer.pt.enabled=true", "fit.trainer.pt.sessions.enabled=true",
    "fit.trainer.help.planner-enabled=false", "fit.trainer.sharing-sweep-ms=86400000"})
class SandboxTrainerCareTest extends SandboxJourneySupport {
    private static final String CARE = "/api/trainer/care";
    private static final String DETAIL = CARE + "/{linkId}";

    @Override
    boolean switchesAccount() {
        return true;
    }

    @Test
    void theSeededRosterShowsOnlyWhatEachMemberAllowed() throws Exception {
        owner.call(post(SANDBOX + "/seed")).andExpect(status().isOk());
        care(CARE);
        var rows = allRows();

        JsonNode list = care(CARE);
        assertThat(list.path("today").asText()).isEqualTo(today().toString());
        assertThat(list.path("members")).hasSize(10);
        int[] left = {9, 2, 4, 13, 1, 0, 10, 22, 6, 7};
        int[] workouts = {1, 2, 1, 0, 0, 1, 1, 1};
        List<String> attention = List.of("[]", "[\"LOW_PT\"]", "[\"PENDING_PT\"]",
            "[\"PENDING_PT\",\"NO_SHARED_WORKOUT_7D\"]", "[\"LOW_PT\",\"NO_SHARED_WORKOUT_7D\"]", "[\"LOW_PT\"]", "[]", "[]",
            "[]", "[\"PENDING_PT\"]");
        for (int number = 1; number <= 10; number++) {
            JsonNode member = listed(list, number);
            assertThat(member.path("pt").path("remaining").asInt()).as("member " + number).isEqualTo(left[number - 1]);
            assertThat(member.path("attention").toString()).as("member " + number).isEqualTo(attention.get(number - 1));
            assertThat(member.path("sharing").asBoolean()).isEqualTo(number <= 8);
            assertThat(member.path("bodyAllowed").asBoolean()).isEqualTo(number <= 7);
            assertThat(member.path("targetsAllowed").asBoolean()).isEqualTo(number <= 6 || number == 8);
            assertThat(member.path("pt").path("pendingCount").asInt()).isEqualTo(List.of(3, 4, 10).contains(number) ? 1 : 0);
            if (number <= 8) {
                assertThat(member.path("workouts7d").asInt()).as("member " + number).isEqualTo(workouts[number - 1]);
                assertThat(member.path("lastDietDate").asText()).isEqualTo(today().toString());
            }
        }

        // Nine and ten have workouts, meals, body records and targets of their own. None of that may show.
        for (int number : List.of(9, 10)) {
            JsonNode detail = care(DETAIL, onlyLink(members.get(number - 1)), 90);
            assertThat(detail.path("member")).isEqualTo(listed(list, number));
            for (String field : List.of("workouts7d", "dietDays7d", "lastWorkoutDate", "lastDietDate")) {
                assertThat(detail.path("member").path(field).isNull()).as(field).isTrue();
            }
            for (String field : List.of("workouts", "dietDays", "body")) assertThat(detail.path(field)).as(field).isEmpty();
            assertThat(detail.path("targets").isNull()).isTrue();
        }
        assertThat(care(DETAIL, onlyLink(members.get(6)), 90).path("targets").isNull()).isTrue();
        assertThat(care(DETAIL, onlyLink(members.get(7)), 90).path("body")).isEmpty();

        // Reading neither writes, ends a share nor uses any AI allowance.
        assertThat(allRows()).isEqualTo(rows);
    }

    @Test
    void theFirstMembersDetailMatchesTheSeededRecords() throws Exception {
        owner.call(post(SANDBOX + "/seed")).andExpect(status().isOk());
        String link = onlyLink(first);
        JsonNode detail = care(DETAIL, link, 28);

        assertThat(dates(detail.path("workouts"))).containsExactly(ago(3), ago(8), ago(15), ago(27));
        JsonNode bench = detail.path("workouts").path(0).path("exercises").path(0);
        assertThat(bench).isEqualTo(json.readTree("""
            {"name":"바벨 벤치프레스","unit":"kg","sets":[{"kg":37.5,"reps":8,"kind":"warmup"},{"kg":50,"reps":5,"kind":"warmup"},
              {"kg":72.5,"reps":5,"kind":"working"},{"kg":65,"reps":6,"kind":"working"},{"kg":65,"reps":5,"kind":"working"}],
             "previousDate":"%s","previousSets":[{"kg":35,"reps":8,"kind":"warmup"},{"kg":50,"reps":5,"kind":"warmup"},
              {"kg":70,"reps":5,"kind":"working"},{"kg":62.5,"reps":6,"kind":"working"},{"kg":62.5,"reps":5,"kind":"working"}],
             "comparison":"EXACT"}""".formatted(ago(15))));
        // The dumbbells and cables of the same two days have no known unit, so they are shown without a comparison.
        for (int i = 1; i < 4; i++) {
            JsonNode other = detail.path("workouts").path(0).path("exercises").path(i);
            assertThat(other.path("comparison").asText()).isEqualTo("UNKNOWN");
            assertThat(other.path("previousSets")).isEmpty();
        }
        // The one before the window is still the previous record.
        assertThat(detail.path("workouts").path(3).path("exercises").path(0).path("previousDate").asText()).isEqualTo(ago(38));

        JsonNode today = detail.path("dietDays").path(0);
        assertThat(today.path("date").asText()).isEqualTo(ago(0));
        assertThat(today.path("kcal").asInt()).isEqualTo(914);
        assertThat(today.path("proteinG").asInt()).isEqualTo(62);
        assertThat(today.path("items")).hasSize(2);
        assertThat(detail.path("dietDays")).hasSize(8);
        assertThat(detail.path("targets")).isEqualTo(json.readTree("{\"kcal\":1800,\"proteinG\":110}"));
        assertThat(detail.path("body")).isEqualTo(json.readTree(
            "[{\"date\":\"%s\",\"weightKg\":70.9,\"bodyFatPct\":20.6,\"muscleKg\":31.5}]".formatted(ago(2))));
        assertThat(dates(care(DETAIL, link, 90).path("body"))).containsExactly(ago(2), ago(28), ago(56), ago(84));

        // Member 5 did not record the protein of an apple.
        JsonNode unknown = care(DETAIL, onlyLink(members.get(4)), 7).path("dietDays").path(0);
        assertThat(unknown.path("kcal").asInt()).isEqualTo(406);
        assertThat(unknown.path("proteinG").isNull()).isTrue();
    }

    /** A grant is bound to the generation of the sandbox owner; the list and the detail must both notice. */
    @Test
    void aGrantFromAnEarlierOwnerGenerationIsClosed() throws Exception {
        owner.call(post(SANDBOX + "/seed")).andExpect(status().isOk());
        String link = onlyLink(first);
        jdbc.update("UPDATE trainer_coach_metric_grants SET owner_epoch = owner_epoch + 1 WHERE link_id = ?", link);
        JsonNode detail = care(DETAIL, link, 90);
        assertThat(detail.path("member")).isEqualTo(listed(care(CARE), 1));
        assertThat(detail.path("member").path("bodyAllowed").asBoolean()).isFalse();
        assertThat(detail.path("body")).isEmpty();
        assertThat(detail.path("targets").isNull()).isTrue();
        assertThat(detail.path("workouts")).isNotEmpty();
    }

    @Test
    void onlyTheOwnersSyntheticTrainerCanOpenIt() throws Exception {
        String link = onlyLink(first);
        String real = connect(trainer, member);
        for (String path : List.of(CARE, CARE + "/" + link)) {
            first.call(get(path)).andExpect(status().isForbidden());
            member.call(get(path)).andExpect(status().isForbidden());
            coach.callWithOwnToken(get(path)).andExpect(status().isUnauthorized());
        }
        // With their own token the owner is a trainer of their own members only, and has none.
        for (Actor stranger : List.of(owner, trainer)) stranger.call(get(DETAIL, link)).andExpect(status().isNotFound());
        for (Actor stranger : List.of(owner, coach)) stranger.call(get(DETAIL, real)).andExpect(status().isNotFound());
        assertThat(body(owner.call(get(CARE)).andExpect(status().isOk())).path("members")).isEmpty();
        assertThat(body(trainer.call(get(CARE)).andExpect(status().isOk())).path("members")).hasSize(1);
        assertThat(care(CARE).path("members")).hasSize(10);

        reset().andExpect(status().isOk());
        coach = new Persona(coach.key);
        coach.call(get(DETAIL, link)).andExpect(status().isNotFound());
    }

    private JsonNode care(String path) throws Exception {
        return checked(body(coach.call(get(path)).andExpect(status().isOk())
            .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))));
    }

    private JsonNode care(String path, String link, int days) throws Exception {
        return checked(body(coach.call(get(path, link).param("days", Integer.toString(days))).andExpect(status().isOk())
            .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))));
    }

    /** Only opaque link and share ids may leave. */
    private JsonNode checked(JsonNode answer) {
        assertThat(answer.toString()).doesNotContain(personaIds()).doesNotContain(owner.id, "@", "합성 데모 기록");
        return answer;
    }

    private JsonNode listed(JsonNode list, int number) {
        String link = onlyLink(members.get(number - 1));
        for (JsonNode member : list.path("members")) {
            if (member.path("linkId").asText().equals(link)) return member;
        }
        throw new AssertionError("Member " + number + " is missing");
    }

    private static List<String> dates(JsonNode rows) {
        List<String> dates = new ArrayList<>();
        rows.forEach(row -> dates.add(row.path("date").asText()));
        return dates;
    }

    private static String ago(int days) {
        return today().minusDays(days).toString();
    }
}
