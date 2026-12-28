package com.fitcore.api.domain.trainer.share;

import java.math.BigDecimal;
import java.util.List;

import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/** 공유 API 의 요청·응답. 트레이너 응답에는 사용자 id 와 원본 기록 id 가 없다. */
public final class ShareContract {

    /** 소문자 UUID. 대소문자만 다른 값이 같은 행으로 잡히지 않게 한다. */
    static final String ID = "[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}";

    private ShareContract() {
    }

    // ---- 요청 ----

    // @AssertTrue 는 null 을 통과시키므로 @NotNull 이 함께 필요하다.
    public record ConsentRequest(
        @NotBlank @Size(max = 40) String noticeVersion,
        @NotNull @AssertTrue Boolean confirmed) {
    }

    public record PreviewRequest(
        @NotNull @Pattern(regexp = ID) String linkId,
        @NotNull ShareItemType itemType,
        @NotNull @Pattern(regexp = ID) String itemId) {
    }

    public record CreateRequest(
        @NotNull @Pattern(regexp = ID) String linkId,
        @NotNull ShareItemType itemType,
        @NotNull @Pattern(regexp = ID) String itemId,
        @NotNull @Pattern(regexp = "[0-9a-f]{64}") String previewHash,
        @NotBlank @Size(max = 40) String noticeVersion,
        @NotNull @AssertTrue Boolean confirmed) {
    }

    // ---- 응답 ----

    public record NoticeLine(String title, String text) {
    }

    public record ConsentView(
        String linkId,
        boolean granted,
        String grantedAt,
        boolean sensitiveAllowed,
        String noticeVersion,
        List<NoticeLine> notice) {
    }

    public record PreviewView(
        String linkId,
        ShareItemType itemType,
        String itemId,
        String previewHash,
        String noticeVersion,
        int shareDays,
        ShareContent content) {
    }

    public record MemberShareView(
        String shareId,
        ShareItemType itemType,
        String itemId,
        String approvedAt,
        String expiresAt,
        ShareContent content) {
    }

    public record ReceivedShareView(
        String shareId,
        ShareItemType itemType,
        String date,
        String approvedAt,
        String expiresAt) {
    }

    public record ReceivedShareDetail(
        String shareId,
        ShareItemType itemType,
        String approvedAt,
        String expiresAt,
        ShareContent content) {
    }

    // ---- 공유되는 내용. 여기에 없는 값은 나가지 않는다. ----

    /** 루틴·운동은 exercises, 식단은 food 만 채운다. minutes 는 루틴이면 예상, 운동이면 실제 시간. */
    public record ShareContent(String date, Integer minutes, List<Exercise> exercises, Food food) {
    }

    public record Exercise(String name, List<ExerciseSet> sets) {
    }

    public record ExerciseSet(int setIndex, String setType, int reps, BigDecimal weightKg, Integer restSec) {
    }

    public record Food(
        String mealType,
        String name,
        BigDecimal amountG,
        int kcal,
        BigDecimal proteinG,
        BigDecimal carbsG,
        BigDecimal fatG) {
    }
}
