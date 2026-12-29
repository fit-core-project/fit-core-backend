package com.fitcore.api.acceptance;

/** The weight routes by link id when each persona calls with its own token. */
class SwitchedSandboxWeightLinkTest extends SandboxWeightLinkAcceptanceTest {
    @Override
    boolean switchesAccount() {
        return true;
    }
}
