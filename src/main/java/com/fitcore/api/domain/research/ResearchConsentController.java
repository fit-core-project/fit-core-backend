package com.fitcore.api.domain.research;

import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.fitcore.api.global.common.util.SecurityUtils;

import jakarta.validation.Valid;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import lombok.RequiredArgsConstructor;

/** 본인의 연구 동의만 다룬다. 대상 사용자 id 를 요청에서 받지 않는다. 로그인만 필요하고 연구 열람 권한과는 관계없다. */
@RestController
@RequiredArgsConstructor
@RequestMapping("/api/v1/research/consents")
public class ResearchConsentController {

    private final ResearchConsentService consents;
    private final SecurityUtils securityUtils;

    public record GrantRequest(@NotBlank String version, @NotNull @AssertTrue Boolean confirmed) {
    }

    @GetMapping
    public ResponseEntity<ResearchConsentOverview> overview() {
        return respond(securityUtils.getCurrentUserId());
    }

    @PutMapping("/{purpose}")
    public ResponseEntity<ResearchConsentOverview> grant(@PathVariable ResearchPurpose purpose,
                                                         @Valid @RequestBody GrantRequest request) {
        String userId = securityUtils.getCurrentUserId();
        consents.grant(userId, purpose, request.version());
        return respond(userId);
    }

    @DeleteMapping("/{purpose}")
    public ResponseEntity<ResearchConsentOverview> withdraw(@PathVariable ResearchPurpose purpose) {
        String userId = securityUtils.getCurrentUserId();
        consents.withdraw(userId, purpose);
        return respond(userId);
    }

    private ResponseEntity<ResearchConsentOverview> respond(String userId) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(consents.overview(userId));
    }
}
