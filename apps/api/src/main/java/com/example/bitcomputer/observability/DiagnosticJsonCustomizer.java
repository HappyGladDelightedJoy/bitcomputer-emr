package com.example.bitcomputer.observability;

import ch.qos.logback.classic.spi.ILoggingEvent;
import org.springframework.boot.json.JsonWriter;
import org.springframework.boot.logging.structured.StructuredLoggingJsonMembersCustomizer;

import java.util.Map;

/** JSON 본문/임의 Map 대신 타입이 있는 진단 인자와 실제 로깅 위치만 사용한다. */
public final class DiagnosticJsonCustomizer implements StructuredLoggingJsonMembersCustomizer<ILoggingEvent> {
    @Override
    public void customize(JsonWriter.Members<ILoggingEvent> members) {
        members.add("diagnostic", DiagnosticJsonCustomizer::fields);
    }

    private static Map<String, Object> fields(ILoggingEvent event) {
        SafeDiagnostic detail = event.getThrowableProxy() == null
                ? SafeDiagnostic.event(SafeDiagnostic.Code.APP_LOG)
                : SafeDiagnostic.fromProxy(event.getThrowableProxy());
        if (event.getArgumentArray() != null) {
            for (Object argument : event.getArgumentArray()) {
                if (argument instanceof SafeDiagnostic safe) { detail = safe; break; }
            }
        }
        Map<String, Object> fields = detail.fields();
        // 스택 탐색 비용은 WARN/ERROR와 명시적인 진단 이벤트에만 사용한다.
        if (event.getLevel().isGreaterOrEqual(ch.qos.logback.classic.Level.WARN)
                || !"APP_LOG".equals(fields.get("code"))) {
            StackTraceElement[] caller = event.getCallerData();
            if (caller != null && caller.length > 0) {
                fields.put("code_file", SafeDiagnostic.file(caller[0].getFileName()));
                fields.put("code_function", SafeDiagnostic.token(caller[0].getClassName()) + "."
                        + SafeDiagnostic.token(caller[0].getMethodName()));
                fields.put("code_line", Math.max(0, caller[0].getLineNumber()));
            }
        }
        return fields;
    }
}
