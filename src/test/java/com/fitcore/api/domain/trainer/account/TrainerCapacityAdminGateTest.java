package com.fitcore.api.domain.trainer.account;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import com.fitcore.api.global.common.util.SecurityUtils;

/** 정원 API 는 fit.trainer.enabled 가 정확히 켜졌을 때만 존재한다. 기본값은 꺼짐이다. */
class TrainerCapacityAdminGateTest {
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
        .withBean(SecurityUtils.class, () -> mock(SecurityUtils.class))
        .withBean(AccountAdminService.class, () -> mock(AccountAdminService.class))
        .withUserConfiguration(TrainerCapacityAdminController.class);

    @Test
    void capacityEndpointsExistOnlyWhenTheFeatureIsOn() {
        runner.run(context -> assertThat(context).doesNotHaveBean(TrainerCapacityAdminController.class));
        runner.withPropertyValues("fit.trainer.enabled=false")
            .run(context -> assertThat(context).doesNotHaveBean(TrainerCapacityAdminController.class));
        runner.withPropertyValues("fit.trainer.enabled=true")
            .run(context -> assertThat(context).hasSingleBean(TrainerCapacityAdminController.class));
    }
}
