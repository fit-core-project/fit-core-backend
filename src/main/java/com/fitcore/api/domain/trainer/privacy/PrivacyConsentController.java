package com.fitcore.api.domain.trainer.privacy;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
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

/** 본인의 동의만 다룬다. 대상 사용자 id 를 요청에서 받지 않는다. */
@RestController
@RequiredArgsConstructor
@RequestMapping("/api/trainer/privacy/consents")
@ConditionalOnProperty(name = "fit.trainer.enabled", havingValue = "true")
public class PrivacyConsentController {

    private final PrivacyConsentService consentService;
    private final SecurityUtils securityUtils;

    public record GrantRequest(@NotBlank String version, @NotNull @AssertTrue Boolean confirmed) {
    }

    @GetMapping
    public ResponseEntity<ConsentOverview> overview() {
        return respond(securityUtils.getCurrentUserId());
    }

    @PutMapping("/{purpose}")
    public ResponseEntity<ConsentOverview> grant(@PathVariable ConsentPurpose purpose,
                                                 @Valid @RequestBody GrantRequest request) {
        String userId = securityUtils.getCurrentUserId();
        consentService.grant(userId, purpose, request.version());
        return respond(userId);
    }

    @DeleteMapping("/{purpose}")
    public ResponseEntity<ConsentOverview> withdraw(@PathVariable ConsentPurpose purpose) {
        String userId = securityUtils.getCurrentUserId();
        consentService.withdraw(userId, purpose);
        return respond(userId);
    }

    private ResponseEntity<ConsentOverview> respond(String userId) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(consentService.overview(userId));
    }
}
