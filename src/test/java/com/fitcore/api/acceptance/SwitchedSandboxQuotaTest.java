package com.fitcore.api.acceptance;

/** The same exemption, caps and refusals when each persona calls with its own token instead of the header. */
class SwitchedSandboxQuotaTest extends SandboxQuotaTest {
    @Override
    boolean switchesAccount() {
        return true;
    }
}
