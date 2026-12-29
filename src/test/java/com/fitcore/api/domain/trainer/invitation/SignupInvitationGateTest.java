package com.fitcore.api.domain.trainer.invitation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** fit.trainer.enabled 가 꺼져 있어도 가입 모듈이 빈을 주입받을 수 있고, 어떤 초대도 통과하지 않는다. */
@SpringBootTest
@ActiveProfiles("test")
class SignupInvitationGateTest {
    @Autowired
    private ApplicationContext context;
    @Autowired
    private SignupInvitation signup;
    @Autowired
    private PlatformTransactionManager transactionManager;

    @Test
    void theBeanExistsAndRefusesEveryCodeWhileTheFeatureIsOff() {
        assertThat(context.getBean("signupInvitation")).isSameAs(signup);
        assertThat(context.getBeanNamesForType(InvitationController.class)).isEmpty();
        assertThatThrownBy(() -> new TransactionTemplate(transactionManager)
            .executeWithoutResult(status -> signup.claim(InvitationCodes.generate(), "synthetic-user")))
            .isInstanceOf(InvitationException.class);
    }
}
