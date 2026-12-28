package com.fitcore.api.domain.workout;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fitcore.api.domain.workout.entity.WorkoutSessionEntity;
import com.fitcore.api.domain.workout.repository.WorkoutSessionRepository;
import com.fitcore.api.domain.workout.service.WorkoutSessionService;
import com.fitcore.api.global.common.util.SecurityUtils;

import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc(addFilters = false)
@ActiveProfiles("test")
class AttendanceIntegrationTest {
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper mapper;
    @Autowired WorkoutSessionRepository sessions;
    @Autowired WorkoutSessionService workouts;
    @MockitoBean SecurityUtils security;

    private String complete(LocalDate date) throws Exception {
        var response = mvc.perform(post("/api/workouts").contentType(MediaType.APPLICATION_JSON).content("""
            {"workoutDate":"%s","sets":[{"exerciseOrder":1,"exerciseId":"test","exerciseNameSnapshot":"Test",
             "setIndex":1,"reps":5}]}
            """.formatted(date))).andExpect(status().isCreated()).andReturn().getResponse();
        return mapper.readTree(response.getContentAsByteArray()).path("id").asText();
    }

    @Test
    void onlyOwnCompletedDatesCountOnceInTheirKoreanCalendarWeek() throws Exception {
        String owner = UUID.randomUUID().toString();
        LocalDate today = LocalDate.now(ZoneId.of("Asia/Seoul"));
        LocalDate monday = today.with(DayOfWeek.MONDAY);
        when(security.getCurrentUserId()).thenReturn(owner);
        complete(today);
        complete(today.plusDays(1));
        String first = complete(monday.minusDays(1));
        String second = complete(monday.minusDays(1));
        sessions.saveAndFlush(WorkoutSessionEntity.builder().workoutDate(monday.minusDays(3)).userId(owner).build());
        when(security.getCurrentUserId()).thenReturn(UUID.randomUUID().toString());
        complete(monday.minusDays(4));
        when(security.getCurrentUserId()).thenReturn(owner);
        mvc.perform(get("/api/workouts/attendance")).andExpect(status().isOk())
            .andExpect(jsonPath("$.length()").value(4))
            .andExpect(jsonPath("$[3].weekStart").value(monday.toString()))
            .andExpect(jsonPath("$[3].actualDays").value(1))
            .andExpect(jsonPath("$[2].actualDays").value(1));
        workouts.deleteWorkoutSession(first);
        mvc.perform(get("/api/workouts/attendance")).andExpect(jsonPath("$[2].actualDays").value(1));
        workouts.deleteWorkoutSession(second);
        mvc.perform(get("/api/workouts/attendance")).andExpect(jsonPath("$[2].actualDays").value(0));
    }
}
