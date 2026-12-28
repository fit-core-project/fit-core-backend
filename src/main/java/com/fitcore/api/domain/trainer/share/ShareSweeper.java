package com.fitcore.api.domain.trainer.share;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import java.util.List;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** 조회가 없어도 만료·탈퇴·원본 변경·철회를 반영한다. 여러 서버가 함께 돌아도 결과가 같다. */
@Slf4j
@Component
@RequiredArgsConstructor
class ShareSweeper {
    private static final int BATCH = 200;

    private final TrainerShareService service;

    @Scheduled(initialDelayString = "${fit.trainer.sharing-sweep-ms:300000}",
        fixedDelayString = "${fit.trainer.sharing-sweep-ms:300000}")
    void sweep() {
        int failed = 0;
        try {
            service.purge();
        } catch (RuntimeException e) {
            failed++;
            log.warn("event=trainer_share_purge_failed type={}", e.getClass().getSimpleName());
        }
        String lastId = "";
        List<String> batch;
        do {
            batch = service.consentIdsAfter(lastId, BATCH);
            for (String consentId : batch) {
                lastId = consentId;
                try {
                    service.recheck(consentId);
                } catch (RuntimeException e) {
                    failed++;
                }
            }
        } while (batch.size() == BATCH);
        if (failed > 0) log.warn("event=trainer_share_sweep_incomplete failed={}", failed);
    }
}
