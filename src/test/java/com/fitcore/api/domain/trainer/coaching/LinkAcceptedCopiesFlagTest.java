package com.fitcore.api.domain.trainer.coaching;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/** 기본값은 꺼짐이다. 켜진 상태는 LinkAcceptedCopiesIntegrationTest 가 확인한다. */
class LinkAcceptedCopiesFlagTest {
    @Test
    void isNotRegisteredUnlessTheFlagIsExplicitlyTrue() {
        ApplicationContextRunner runner = new ApplicationContextRunner().withUserConfiguration(LinkAcceptedCopies.class);
        runner.run(context -> assertThat(context).hasNotFailed().doesNotHaveBean(AcceptedCopies.class));
        runner.withPropertyValues("fit.trainer.enabled=false")
            .run(context -> assertThat(context).hasNotFailed().doesNotHaveBean(AcceptedCopies.class));
    }
}
