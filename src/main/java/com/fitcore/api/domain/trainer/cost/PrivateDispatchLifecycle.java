package com.fitcore.api.domain.trainer.cost;

import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.time.Clock;
import java.util.Optional;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.SmartLifecycle;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * 설정이 모두 올바를 때만 비공개 창구를 연다. 설정이 잘못됐거나 주소를 쓸 수 없으면 로그인과 기록은 그대로 두고
 * 창구만 닫아 둔다. 그러면 AI 서버는 확인을 받지 못해 외부 모델을 부르지 않는다.
 */
@Slf4j
@Component
class PrivateDispatchLifecycle implements SmartLifecycle {
    private final Optional<PrivateDispatchConfig> config;
    private final PrivateDispatchLedger ledger;
    private final Clock clock;
    private PrivateDispatchServer server;

    @Autowired
    PrivateDispatchLifecycle(Environment environment, AiBudgetStore store, JdbcTemplate jdbc,
                             PlatformTransactionManager transactionManager) {
        this(read(environment), new PrivateDispatchLedger(store, jdbc, transactionManager, Clock.systemUTC()),
            Clock.systemUTC());
    }

    PrivateDispatchLifecycle(Optional<PrivateDispatchConfig> config, PrivateDispatchLedger ledger, Clock clock) {
        this.config = config;
        this.ledger = ledger;
        this.clock = clock;
    }

    @Override
    public synchronized void start() {
        if (server != null || config.isEmpty()) {
            return;
        }
        PrivateDispatchConfig values = config.get();
        try {
            server = new PrivateDispatchServer(values.bind(), values.peer(),
                new PrivateDispatchVerifier(values.mac(), ledger, clock));
            log.info("event=ai_dispatch_listener_started");
        } catch (IOException | RuntimeException e) {
            log.error("event=ai_dispatch_listener_unavailable type={}", e.getClass().getSimpleName());
        }
    }

    @Override
    public synchronized void stop() {
        if (server != null) {
            server.close();
            server = null;
            log.info("event=ai_dispatch_listener_stopped");
        }
    }

    @Override
    public synchronized boolean isRunning() {
        return server != null;
    }

    @Override
    public boolean isAutoStartup() {
        return config.isPresent();
    }

    /** 공개 웹 서버보다 먼저 열고 나중에 닫는다. 종료 중에 끝나 가는 AI 요청도 확인을 받을 수 있다. */
    @Override
    public int getPhase() {
        return 0;
    }

    private static Optional<PrivateDispatchConfig> read(Environment environment) {
        try {
            return PrivateDispatchConfig.read(environment::getProperty);
        } catch (IllegalArgumentException e) {
            log.error("event=ai_dispatch_listener_config_invalid");
            return Optional.empty();
        }
    }
}
