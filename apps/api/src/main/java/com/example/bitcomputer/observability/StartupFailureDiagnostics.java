package com.example.bitcomputer.observability;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationFailedEvent;
import org.springframework.context.ApplicationListener;

/** Bean 생성 전 실패도 메시지/설정 값 없이 기록한다. 앱을 재시도하거나 예외를 삼키지 않는다. */
public final class StartupFailureDiagnostics implements ApplicationListener<ApplicationFailedEvent> {
    private static final Logger log = LoggerFactory.getLogger(StartupFailureDiagnostics.class);

    @Override
    public void onApplicationEvent(ApplicationFailedEvent event) {
        log.error("애플리케이션 기동 실패 - {}", SafeDiagnostic.error(event.getException())
                .stage(SafeDiagnostic.Stage.STARTUP));
    }
}
