package com.fitcore.api.acceptance;

/** The whole weight contract when each persona calls with its own token. */
class SwitchedSandboxWeightTest extends SandboxWeightAcceptanceTest {
    @Override
    boolean switchesAccount() {
        return true;
    }
}
