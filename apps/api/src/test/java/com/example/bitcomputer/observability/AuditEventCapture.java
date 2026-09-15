package com.example.bitcomputer.observability;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.slf4j.LoggerFactory;
import org.slf4j.event.KeyValuePair;

import java.util.List;

/**
 * {@code emr.audit} 로거에 붙는 메모리 appender. try-with-resources 로 열고 닫는다 -
 * 닫지 않으면 다음 테스트가 앞 테스트의 이벤트를 본다.
 */
public final class AuditEventCapture implements AutoCloseable {
    private final Logger logger;
    private final ListAppender<ILoggingEvent> appender = new ListAppender<>();

    public AuditEventCapture() {
        logger = (Logger) LoggerFactory.getLogger(AuditEvents.LOGGER_NAME);
        appender.start();
        logger.addAppender(appender);
    }

    public List<ILoggingEvent> events() {
        return List.copyOf(appender.list);
    }

    public List<ILoggingEvent> byAction(String action) {
        return appender.list.stream()
                .filter(event -> action.equals(kv(event, "action")))
                .toList();
    }

    /** 이벤트의 key-value 값. 키가 없으면 null. */
    public static String kv(ILoggingEvent event, String key) {
        List<KeyValuePair> pairs = event.getKeyValuePairs();
        if (pairs == null) {
            return null;
        }
        return pairs.stream()
                .filter(pair -> key.equals(pair.key))
                .map(pair -> String.valueOf(pair.value))
                .findFirst()
                .orElse(null);
    }

    @Override
    public void close() {
        logger.detachAppender(appender);
        appender.stop();
    }
}
