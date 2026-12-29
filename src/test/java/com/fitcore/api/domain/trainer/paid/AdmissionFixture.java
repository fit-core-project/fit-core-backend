package com.fitcore.api.domain.trainer.paid;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.doAnswer;

import java.util.UUID;

/** 가짜 게이트가 크레딧 확인을 통과시키게 한다. 크레딧이 아니라 그 뒤의 전송이나 금액을 보는 테스트에서 쓴다. */
public final class AdmissionFixture {
    private AdmissionFixture() {
    }

    /** mock 과 spy 모두에 쓴다. spy 의 실제 확인은 실행하지 않는다. */
    public static void admitWithoutCredits(PaidAiGate gate) {
        doAnswer(call -> PaidAiAdmission.creditFree(UUID.randomUUID().toString()))
            .when(gate).admit(any(), anyBoolean());
    }
}
