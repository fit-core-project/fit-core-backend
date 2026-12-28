package com.fitcore.api.domain.trainer.account;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

/** fit.trainer.enabled 를 일부러 넣지 않았다. 기본값은 꺼짐이어야 하고, 소유자 관리자에게도 경로가 없어야 한다. */
@SpringBootTest
class AccountDetailDisabledTest extends AccountDetailTestSupport {
    @Autowired
    private ObjectProvider<AccountDetailController> controller;

    @Test
    void theEndpointDoesNotExistByDefault() throws Exception {
        Login member = newMember();

        assertThat(controller.getIfAvailable()).isNull();
        read(path(member.userId()), masterToken).andExpect(status().isNotFound())
            .andExpect(content().string(not(containsString(member.userId()))));
        read(path(member.userId()), token(member)).andExpect(status().isForbidden());
        mockMvc.perform(get(path(member.userId()))).andExpect(status().isUnauthorized());
    }
}
