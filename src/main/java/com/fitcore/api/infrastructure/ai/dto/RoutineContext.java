package com.fitcore.api.infrastructure.ai.dto;

import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * 루틴을 만들 때 AI 서버로만 보내는 본인의 프로필과 최근 기록. 안쪽 필드는 fit-core-ai 의 UserProfileContext,
 * RecentSetRecord 와 이름이 같다.
 *
 * <p>회원 요청에서 읽지 않고 저장하거나 응답에 넣지 않는다. 그래서 요청 DTO 이자 저장용 스냅샷의 원본인
 * AiRoutineRequest 에 넣지 않는다. RestClient 의 디버그 로그가 본문의 toString 을 남기므로 모두 값을 숨긴다.
 *
 * <p>전송에는 Jackson 3, 앱의 ObjectMapper 에는 Jackson 2 를 쓴다. 이름은 둘 다 읽는 JsonProperty 로만 정한다.
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record RoutineContext(
    @JsonProperty("version") int version,
    @JsonProperty("actorId") String actorId,
    @JsonProperty("profile") Profile profile,
    @JsonProperty("recentSets") List<RecentSet> recentSets
) {
    private static final int VERSION = 1;
    private static final String HIDDEN = "[hidden]";

    /** @param profile 저장된 프로필이 없으면 null. 키는 그대로 보낸다. */
    public RoutineContext(String actorId, Profile profile, List<RecentSet> recentSets) {
        this(VERSION, actorId, profile, recentSets);
    }

    @Override
    public String toString() {
        return HIDDEN;
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Profile(
        @JsonProperty("goal_type") String goalType,
        @JsonProperty("split_type") String splitType,
        @JsonProperty("split_label") String splitLabel,
        @JsonProperty("experience_level") String experienceLevel,
        @JsonProperty("strength_baseline") Map<String, Strength> strengthBaseline,
        @JsonProperty("equipment_access") List<String> equipmentAccess,
        @JsonProperty("pain_areas") List<PainArea> painAreas
    ) {
        @Override
        public String toString() {
            return HIDDEN;
        }
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Strength(
        @JsonProperty("exercise_id") String exerciseId,
        @JsonProperty("exercise_name_snapshot") String exerciseNameSnapshot,
        @JsonProperty("weight_kg") double weightKg,
        @JsonProperty("reps") int reps
    ) {
        @Override
        public String toString() {
            return HIDDEN;
        }
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record PainArea(
        @JsonProperty("body_part") String bodyPart,
        @JsonProperty("side") String side,
        @JsonProperty("severity") String severity
    ) {
        @Override
        public String toString() {
            return HIDDEN;
        }
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record RecentSet(
        @JsonProperty("exercise_id") String exerciseId,
        @JsonProperty("exercise_name") String exerciseName,
        @JsonProperty("primary_muscle") String primaryMuscle,
        @JsonProperty("weight_kg") Double weightKg,
        @JsonProperty("reps") int reps,
        @JsonProperty("rir") Double rir,
        @JsonProperty("rpe") Double rpe,
        @JsonProperty("is_failure") boolean failure,
        @JsonProperty("equipment_type") String equipmentType,
        @JsonProperty("movement_type") String movementType
    ) {
        @Override
        public String toString() {
            return HIDDEN;
        }
    }
}
