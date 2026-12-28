package com.fitcore.api.infrastructure.ai.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonCreator;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.util.Collections;
import java.util.List;
import java.util.Map;

@Getter
@Setter
@Builder
@NoArgsConstructor(onConstructor_ = @JsonCreator)
@AllArgsConstructor
public class AiRoutineRequest {
    private String userId;
    @JsonAlias("target_split_label")
    @Size(max = 64)
    private String targetSplitLabel; // "push", "pull", "legs" 등
    @Builder.Default
    @JsonAlias("target_muscles")
    @NotNull @Size(max = 20)
    private List<@NotBlank @Size(max = 128) String> targetMuscles = Collections.emptyList();
    @Builder.Default
    @JsonAlias("readiness_level")
    @Pattern(regexp = "(?i)low|normal|high")
    private String readinessLevel = "normal";
    @JsonAlias("time_available_min")
    @Min(10) @Max(180)
    private int timeAvailableMin;
    @Builder.Default
    @JsonAlias("pain_areas")
    @NotNull @Size(max = 30)
    private List<@NotNull @Size(max = 3) Map<@Size(max = 32) String, @Size(max = 128) String>> painAreas = Collections.emptyList();
    @Builder.Default
    @JsonAlias("doms_data")
    @NotNull @Size(max = 30)
    private Map<@NotBlank @Size(max = 128) String, @NotNull @Min(1) @Max(3) Integer> domsData = Collections.emptyMap();
    @Builder.Default
    @NotNull @Size(max = 50)
    private List<@NotBlank @Size(max = 128) String> equipment = Collections.emptyList();
    @Size(max = 64)
    private String goal;
    @JsonAlias("user_note")
    @Size(max = 1000)
    private String userNote;
    @Builder.Default
    @JsonAlias("preferred_exercise_ids")
    @NotNull @Size(max = 300)
    private List<@NotBlank @Size(max = 128) String> preferredExerciseIds = Collections.emptyList();
    @Builder.Default
    @JsonAlias("unpreferred_exercise_ids")
    @NotNull @Size(max = 300)
    private List<@NotBlank @Size(max = 128) String> unpreferredExerciseIds = Collections.emptyList();
}
