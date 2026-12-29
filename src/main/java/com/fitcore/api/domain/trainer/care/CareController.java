package com.fitcore.api.domain.trainer.care;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;

import java.util.Set;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.fitcore.api.domain.trainer.care.CareContract.CareDetail;
import com.fitcore.api.domain.trainer.care.CareContract.CareList;
import com.fitcore.api.global.error.ErrorCode;
import com.fitcore.api.global.error.exception.BusinessException;

@RestController
@RequiredArgsConstructor
@RequestMapping("/api/trainer/care")
@ConditionalOnProperty(name = "fit.trainer.enabled", havingValue = "true")
@Tag(name = "Trainer Care API", description = "트레이너의 회원 관리 목록과 회원별 공유 기록·PT 요약")
public class CareController {
    private static final Set<String> DAYS = Set.of("7", "28", "90");

    private final CareService service;

    /** 모든 핸들러보다 먼저 실행되므로 오류 응답에도 적용된다. */
    @ModelAttribute
    public void preventCaching(HttpServletResponse response) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
    }

    @GetMapping
    @Operation(summary = "회원 관리 목록", description = "지금 연결된 회원마다 PT 와, 회원이 공유한 기록의 요약만 줍니다.")
    public ResponseEntity<CareList> list() {
        return ResponseEntity.ok(service.list());
    }

    /** days 는 문자열로 받는다. 숫자로 받으면 "+7" 이나 "007" 도 받아들인다. */
    @GetMapping("/{linkId}")
    @Operation(summary = "회원 관리 상세", description = "days 는 7, 28, 90 중 하나이고 오늘(KST)을 포함합니다. 허락하지 않은 항목은 비어 있습니다.")
    public ResponseEntity<CareDetail> detail(@PathVariable String linkId, @RequestParam(defaultValue = "28") String days) {
        if (!DAYS.contains(days)) throw new BusinessException(ErrorCode.INVALID_INPUT_VALUE);
        return ResponseEntity.ok(service.detail(linkId, Integer.parseInt(days)));
    }
}
