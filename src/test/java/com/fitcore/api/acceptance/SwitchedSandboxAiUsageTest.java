package com.fitcore.api.acceptance;

/** The same counts, limits, budget and statistics when each persona calls with its own token. */
class SwitchedSandboxAiUsageTest extends OwnerSandboxAiUsageTest {
    @Override
    boolean switchesAccount() {
        return true;
    }
}
