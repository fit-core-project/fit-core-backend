package com.fitcore.api.domain.trainer.coaching;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import com.fitcore.api.domain.trainer.account.TrainerAccess;
import com.fitcore.api.domain.trainer.link.TrainerLinks;
import com.fitcore.api.domain.trainer.share.TrainerShares;
import com.fitcore.api.global.common.util.SecurityUtils;

/** 실제 커밋이 필요한 동시 재시도라 테스트 트랜잭션을 쓰지 않고 직접 정리한다. */
@SpringBootTest(properties = "fit.trainer.enabled=true")
@ActiveProfiles("test")
class TrainerCoachingConcurrencyTest {
    @Autowired
    private CoachingCommentService comments;
    @Autowired
    private JdbcTemplate jdbc;

    @MockitoBean
    private SecurityUtils securityUtils;
    @MockitoBean
    private TrainerAccess access;
    @MockitoBean
    private TrainerLinks links;
    @MockitoBean
    private TrainerShares shares;
    @MockitoBean
    private AcceptedCopies acceptedCopies;

    private final String member = UUID.randomUUID().toString();
    private final String trainer = UUID.randomUUID().toString();
    private final String link = UUID.randomUUID().toString();
    private final String share = UUID.randomUUID().toString();

    @AfterEach
    void cleanUp() {
        jdbc.update("DELETE FROM user_profiles WHERE user_id IN (?, ?)", member, trainer);
    }

    @Test
    void simultaneousRetriesStoreOneCommentAndReturnTheSameResult() throws Exception {
        for (String id : List.of(member, trainer)) {
            jdbc.update("INSERT INTO user_profiles (user_id, email) VALUES (?, ?)", id, id + "@fitcore.test");
        }
        when(securityUtils.getCurrentUserId()).thenReturn(trainer);
        when(access.activeTrainer(trainer)).thenReturn(true);
        when(links.active(link)).thenReturn(true);
        when(links.memberId(link)).thenReturn(member);
        when(links.trainerId(link)).thenReturn(trainer);
        when(shares.active(anyString(), anyString())).thenReturn(true);

        var request = new CoachingDtos.CommentRequest(UUID.randomUUID().toString(), null, "동시 재시도");
        int threads = 4;
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(threads);
        Set<String> ids = new HashSet<>();
        try {
            List<Future<String>> results = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                results.add(executor.submit(() -> {
                    start.await();
                    return comments.add(link, share, request).commentId();
                }));
            }
            start.countDown();
            for (Future<String> result : results) {
                ids.add(result.get(20, TimeUnit.SECONDS));
            }
        } finally {
            executor.shutdownNow();
        }

        assertThat(ids).hasSize(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM trainer_coaching_comments WHERE link_id = ?",
            Integer.class, link)).isEqualTo(1);
    }
}
