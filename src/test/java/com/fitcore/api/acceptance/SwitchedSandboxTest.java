package com.fitcore.api.acceptance;

import java.util.UUID;

import org.junit.jupiter.api.Test;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Every journey, isolation, administration and reset test of the header sandbox, with each persona on its own token. */
class SwitchedSandboxTest extends OwnerSandboxTest {
    @Override
    boolean switchesAccount() {
        return true;
    }

    /** The one difference: the caller holds a token that has ended, not an owner's login that lacks permission. */
    @Test
    @Override
    void ownerAuthorityIsCheckedAgainOnEveryRequest() throws Exception {
        first.call(get(PROFILE)).andExpect(status().isOk());
        jdbc.update("UPDATE social_accounts SET provider_id = ? WHERE user_id = ?", "moved-" + UUID.randomUUID(), owner.id);
        first.call(get(PROFILE)).andExpect(status().isUnauthorized())
            .andExpect(jsonPath("$.code").value("SANDBOX_TOKEN_INVALID"));
        enter(owner, "MEMBER_1").andExpect(status().isForbidden());

        // The next owner starts empty, and the token of the previous sandbox stays dead.
        Actor next = registerOperator();
        enter(next, "MEMBER_1").andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("SANDBOX_NOT_READY"));
        first.call(get(PROFILE)).andExpect(status().isUnauthorized());
    }
}
