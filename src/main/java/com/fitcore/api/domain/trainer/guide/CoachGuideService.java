package com.fitcore.api.domain.trainer.guide;

import lombok.RequiredArgsConstructor;

import java.util.List;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import com.fitcore.api.domain.trainer.account.TrainerAccess;
import com.fitcore.api.domain.trainer.guide.CoachGuide.Role;
import com.fitcore.api.global.auth.jwt.JwtFilter;
import com.fitcore.api.global.common.util.SecurityUtils;
import com.fitcore.api.global.error.ErrorCode;
import com.fitcore.api.global.error.exception.BusinessException;

/**
 * 활동 중인 승인 트레이너에게만 트레이너용 안내를 준다. 관리자 예외는 없고, 요청마다 역할을 DB 에서 다시 확인한다.
 * 회원 기록을 읽는 의존성이 없으며 질문을 저장하거나 로그로 남기지 않는다.
 */
@Service
@ConditionalOnProperty(name = {"fit.trainer.enabled", "fit.trainer.help.enabled"}, havingValue = "true")
@RequiredArgsConstructor
public class CoachGuideService {
    static final int MAX_QUESTION_LENGTH = 200;

    private final SecurityUtils securityUtils;
    private final TrainerAccess trainerAccess;
    private final Environment environment;

    public List<CoachGuide> guides() {
        String userId = securityUtils.getCurrentUserId();
        if (JwtFilter.DEMO_USER_ID.equals(userId)) {
            throw new BusinessException(ErrorCode.ACCESS_DENIED);
        }
        trainerAccess.requireTrainer(userId);
        if (trainerAccess.outsideOwnSandbox(userId)) {
            throw new BusinessException(ErrorCode.ACCESS_DENIED);
        }
        return CoachGuides.visible(Role.TRAINER, this::enabled);
    }

    /** 근거가 되는 안내가 없으면 빈 목록. */
    public List<CoachGuide> search(String question) {
        List<CoachGuide> allowed = guides();
        if (question == null || question.isBlank() || question.length() > MAX_QUESTION_LENGTH) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        return CoachGuideSearch.find(question, allowed);
    }

    /** 다른 트레이너 API 의 @ConditionalOnProperty 와 같은 규칙. 모두 켜져야 하고 "1" 이나 "yes" 는 켜짐이 아니다. */
    private boolean enabled(CoachFeature feature) {
        return feature.flags().stream().allMatch(flag -> "true".equalsIgnoreCase(environment.getProperty(flag)));
    }
}
