package com.fitcore.api.domain.trainer.guide;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;

import java.util.List;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequiredArgsConstructor
@RequestMapping("/api/trainer/help")
@ConditionalOnProperty(name = {"fit.trainer.enabled", "fit.trainer.help.enabled"}, havingValue = "true")
@Tag(name = "Trainer Help API", description = "트레이너용 사용 안내와 안내 검색")
public class CoachGuideController {
    private final CoachGuideService guideService;

    /** Spring MVC 가 DEBUG 로그에 본문 객체를 남길 수 있어 질문을 가린다. */
    public record SearchRequest(String question) {
        @Override
        public String toString() {
            return "[redacted]";
        }
    }

    public record SearchResponse(List<CoachGuide> results) {
    }

    /** 모든 핸들러보다 먼저 실행되므로 오류 응답에도 적용된다. */
    @ModelAttribute
    public void preventCaching(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
    }

    @GetMapping("/guides")
    @Operation(summary = "트레이너 사용 안내", description = "켜져 있는 기능의 안내만 돌려줍니다.")
    public ResponseEntity<List<CoachGuide>> guides() {
        return ResponseEntity.ok(guideService.guides());
    }

    @PostMapping("/search")
    @Operation(summary = "사용 안내 검색", description = "안내 문구에서만 찾습니다. 근거가 없으면 빈 목록입니다.")
    public ResponseEntity<SearchResponse> search(@RequestBody SearchRequest request) {
        return ResponseEntity.ok(new SearchResponse(guideService.search(request.question())));
    }
}
