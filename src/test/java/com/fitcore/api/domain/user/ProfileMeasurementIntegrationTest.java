package com.fitcore.api.domain.user;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import com.fitcore.api.domain.user.entity.UserProfileEntity;
import com.fitcore.api.domain.user.repository.UserRepository;
import com.fitcore.api.global.common.util.SecurityUtils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc(addFilters = false)
@ActiveProfiles("test")
class ProfileMeasurementIntegrationTest {
    @Autowired MockMvc mvc;
    @Autowired UserRepository users;
    @MockitoBean SecurityUtils security;
    private UserProfileEntity member;

    @BeforeEach
    void signIn() {
        member = createMember();
        when(security.getCurrentUserId()).thenReturn(member.getUserId());
    }

    private UserProfileEntity createMember() {
        return users.saveAndFlush(UserProfileEntity.builder().email(UUID.randomUUID() + "@fitcore.test")
            .nickname("Member-" + UUID.randomUUID()).build());
    }

    private ResultActions update(String body) throws Exception {
        return mvc.perform(put("/api/profile/me").contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private ResultActions measurements(String array) throws Exception {
        return update("{\"bodyCompositionSnapshot\":" + array + "}");
    }

    @Test
    void measuredScoresRoundTripPrivatelyWithoutInferringMissingScoresOrSavingImages() throws Exception {
        String history = """
            [{"bodyWeightKg":60.0},{"measuredAt":"2026-01-01","inBodyScore":1},
             {"measuredAt":"2026-01-29","inBodyScore":200,"source":"manual","image":"synthetic-pixels"},
             {"measuredAt":"2026-01-29","bodyWeightKg":59.5,"inBodyScore":null}]
            """;
        measurements(history).andExpect(status().isOk());
        measurements(history).andExpect(status().isOk());
        update("{\"trainingDaysPerWeek\":4}").andExpect(status().isOk());
        var response = mvc.perform(get("/api/profile/me")).andExpect(status().isOk())
            .andExpect(jsonPath("$.bodyCompositionSnapshot.length()").value(4))
            .andExpect(jsonPath("$.bodyCompositionSnapshot[0].inBodyScore").value(200))
            .andExpect(jsonPath("$.bodyCompositionSnapshot[1].inBodyScore").doesNotHaveJsonPath())
            .andExpect(jsonPath("$.bodyCompositionSnapshot[2].inBodyScore").value(1))
            .andExpect(jsonPath("$.bodyCompositionSnapshot[3].inBodyScore").doesNotHaveJsonPath())
            .andReturn().getResponse();
        assertThat(response.getContentAsString()).doesNotContain("synthetic-pixels");
        when(security.getCurrentUserId()).thenReturn(createMember().getUserId());
        mvc.perform(get("/api/profile/me")).andExpect(jsonPath("$.bodyCompositionSnapshot").isEmpty());
        when(security.getCurrentUserId()).thenReturn(member.getUserId());
        measurements("[]").andExpect(status().isOk());
        mvc.perform(get("/api/profile/me")).andExpect(jsonPath("$.bodyCompositionSnapshot").isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1", "201", "84.9", "\"87\"", "false"})
    void invalidScoresAreNeverRoundedOrCoerced(String score) throws Exception {
        measurements("[{\"measuredAt\":\"2026-01-01\",\"inBodyScore\":" + score + "}]")
            .andExpect(status().isBadRequest());
    }

    @Test
    void datedMeasurementRequiresRealPastOrPresentCalendarDate() throws Exception {
        measurements("[{\"inBodyScore\":72}]").andExpect(status().isBadRequest());
        measurements("[{\"measuredAt\":\"2026-02-30\",\"inBodyScore\":72}]").andExpect(status().isBadRequest());
        LocalDate today = LocalDate.now(ZoneId.of("Asia/Seoul"));
        measurements("[{\"measuredAt\":\"" + today.plusDays(1) + "\",\"inBodyScore\":72}]")
            .andExpect(status().isBadRequest());
        measurements("[{\"measuredAt\":\"" + today + "\",\"inBodyScore\":72}]").andExpect(status().isOk());
    }

    @Test
    void sameDayScoreDuplicatesCannotOverwriteTheExistingList() throws Exception {
        String score = "{\"measuredAt\":\"2026-01-01\",\"inBodyScore\":76}";
        measurements("[" + score + "]").andExpect(status().isOk());
        measurements("[" + score + "," + score + "]").andExpect(status().isBadRequest());
        measurements("[" + score + "," + score.replace("76", "77") + "]").andExpect(status().isBadRequest());
        mvc.perform(get("/api/profile/me")).andExpect(jsonPath("$.bodyCompositionSnapshot.length()").value(1))
            .andExpect(jsonPath("$.bodyCompositionSnapshot[0].inBodyScore").value(76));
    }

    @Test
    void nicknameChecksExcludeSelfAndUseSameComparisonOnWrite() throws Exception {
        String name = member.getNickname();
        mvc.perform(get("/api/profile/check-nickname/{nickname}", name)).andExpect(jsonPath("$").value(false));
        var other = createMember();
        when(security.getCurrentUserId()).thenReturn(other.getUserId());
        mvc.perform(get("/api/profile/check-nickname/{nickname}", " " + name.toUpperCase() + " "))
            .andExpect(status().isOk()).andExpect(jsonPath("$").value(true));
        update("{\"nickname\":\" " + name.toLowerCase() + " \"}").andExpect(status().isConflict());
        assertThat(users.findById(other.getUserId()).orElseThrow().getNickname()).isEqualTo(other.getNickname());
    }
}
