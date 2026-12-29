package com.fitcore.api.domain.weight.recommend;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;

import jakarta.validation.Valid;

import java.util.List;
import java.util.Map;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.fitcore.api.domain.weight.trainer.WeightMemberAlias;

@RestController
@RequiredArgsConstructor
@RequestMapping("/api/weight")
@Tag(name = "Weight Recommendation API", description = "세트별 중량 추천")
public class WeightRecommendationController {
    private final WeightRecommendationService recommendations;
    private final WeightMemberAlias alias;

    @PostMapping("/recommend")
    @Operation(summary = "다음 세트 중량 추천", description = "로그인한 본인의 기록으로 계산합니다. AI 를 쓰지 않습니다.")
    public ResponseEntity<WeightRecommendation> recommend(@Valid @RequestBody WeightRecommendRequest request) {
        return ResponseEntity.ok(recommendations.recommend(request));
    }

    @GetMapping("/members/{memberId}/feedback")
    @Operation(summary = "담당 회원의 중량 추천 결과", description = "회원이 공유를 켠 현재 담당 트레이너만 볼 수 있습니다."
        + " memberId 자리에 그 회원과의 linkId 를 보내도 됩니다.")
    public ResponseEntity<List<Map<String, Object>>> memberFeedback(@PathVariable String memberId) {
        return ResponseEntity.ok(recommendations.memberFeedback(alias.memberId(memberId)));
    }
}
