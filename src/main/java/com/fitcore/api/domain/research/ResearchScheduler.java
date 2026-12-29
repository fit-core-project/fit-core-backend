package com.fitcore.api.domain.research;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.temporal.TemporalAdjusters;

import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/** 끝난 주의 보고서를 만들고 보관 기간이 지난 것을 지운다. 이미 만든 주는 건너뛰므로 여러 번 실행해도 안전하다. */
@Slf4j
@Component
@RequiredArgsConstructor
class ResearchScheduler {

    /** 서버가 꺼져 있어 건너뛴 주도 다음 실행에서 채운다. 그때도 지금 동의한 회원만 센다. */
    private static final int CATCH_UP_WEEKS = 4;

    private final ResearchReportBuilder builder;

    /** 탈퇴 계정을 완전히 지우는 04:00 작업 다음에 실행한다. */
    @Scheduled(cron = "0 10 5 * * *", zone = "Asia/Seoul")
    void run() {
        run(LocalDate.now(ResearchPolicy.KST));
    }

    void run(LocalDate today) {
        LocalDate thisWeek = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
        for (int weeks = CATCH_UP_WEEKS; weeks > 0; weeks--) {
            for (ResearchPurpose purpose : ResearchPurpose.values()) {
                create(purpose, thisWeek.minusWeeks(weeks));
            }
        }
        builder.purge(today);
    }

    /** 하나가 실패해도 나머지는 만든다. 실패한 것은 다음 날 다시 만든다. */
    private void create(ResearchPurpose purpose, LocalDate weekStart) {
        try {
            builder.create(purpose, weekStart);
        } catch (DuplicateKeyException e) {
            log.info("event=research_report_already_created purpose={} week={}", purpose, weekStart);
        } catch (DataAccessException | ResearchReportBuilder.CohortChangedException e) {
            log.warn("event=research_report_postponed purpose={} week={} type={}",
                purpose, weekStart, e.getClass().getSimpleName());
        }
    }
}
