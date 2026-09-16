package com.example.bitcomputer.observability;

import ch.qos.logback.classic.spi.IThrowableProxy;
import ch.qos.logback.classic.spi.StackTraceElementProxy;
import ch.qos.logback.classic.spi.ThrowableProxy;

import java.sql.SQLException;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** 원문 메시지/인자와 분리한 진단 계약. 자유 텍스트를 받는 필드는 없다. */
public final class SafeDiagnostic {
    public enum Code {
        APP_LOG, EXCEPTION, DB_CONSTRAINT, REQUEST_BODY_INVALID, REQUEST_PARAMETER_INVALID,
        REQUEST_FAILED, FILE_STORAGE_FAILED, UPSTREAM_FAILED, JOB_FAILED, JOB_COMPLETED,
        JOB_STARTED, JOB_TIMEOUT, JOB_IGNORED, MQ_PAYLOAD_INVALID, MQ_RETRY_SCHEDULED,
        AUDIT_WRITE_FAILED, CONFIGURATION_FAILED
    }

    public enum Dependency { APPLICATION, RDS, REDIS, MQ, STORAGE, LLM, ARANGO }
    public enum Stage { PARSE, RUN, PUBLISH, CONNECT, CONSUME_RESULT, SAVE, STARTUP, UPSTREAM }

    private static final Pattern TOKEN = Pattern.compile("[A-Za-z_$][A-Za-z0-9_.$<>-]{0,199}");
    private static final Pattern FILE = Pattern.compile("[A-Za-z0-9_.-]{1,120}\\.(?:java|kt|scala)");
    private static final Pattern UUID = Pattern.compile("[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}");
    private static final Set<String> CONFIG_KEYS = Set.of("DB_HOST", "DB_PORT", "DB_NAME", "DB_USERNAME", "DB_PASSWORD",
            "SPRING_DATASOURCE_URL", "SPRING_DATASOURCE_USERNAME", "SPRING_DATASOURCE_PASSWORD",
            "RABBITMQ_HOST", "RABBITMQ_PORT", "RABBITMQ_USERNAME", "RABBITMQ_PASSWORD",
            "REDIS_HOST", "REDIS_PORT", "REDIS_PASSWORD", "JWT_SECRET", "ARANGO_HOSTS", "ARANGO_PASSWORD",
            "ARANGO_DATABASE", "ARANGO_USER", "MYSQL_HOST", "MYSQL_PORT", "MYSQL_DATABASE", "MYSQL_USER",
            "MYSQL_PASSWORD", "IMAGE_STORAGE_PATH", "GEMINI_API_KEY");
    private final Map<String, Object> fields = new LinkedHashMap<>();

    private SafeDiagnostic(Code code) {
        fields.put("schema", "emr.diagnostic.v1");
        fields.put("code", code.name());
    }

    public static SafeDiagnostic event(Code code) { return new SafeDiagnostic(code); }

    public static SafeDiagnostic error(Throwable error) {
        return error == null ? event(Code.APP_LOG) : fromProxy(new ThrowableProxy(error));
    }

    static SafeDiagnostic fromProxy(IThrowableProxy error) {
        SafeDiagnostic detail = event(Code.EXCEPTION);
        if (error == null) return detail;
        detail.fields.put("error_type", token(error.getClassName()));
        StringBuilder stack = new StringBuilder();
        Set<IThrowableProxy> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        IThrowableProxy current = error;
        while (current != null && seen.size() < 8 && seen.add(current)) {
            if (seen.size() > 1) stack.append("Caused by: ");
            stack.append(token(current.getClassName())).append('\n');
            StackTraceElementProxy[] frames = current.getStackTraceElementProxyArray();
            if (frames != null) {
                for (int i = 0; i < Math.min(frames.length, 16); i++) {
                    StackTraceElement f = frames[i].getStackTraceElement();
                    stack.append("\tat ").append(token(f.getClassName())).append('.')
                            .append(token(f.getMethodName())).append('(').append(file(f.getFileName()))
                            .append(':').append(Math.max(0, f.getLineNumber())).append(")\n");
                }
            }
            if (current instanceof ThrowableProxy proxy && proxy.getThrowable() instanceof SQLException sql) {
                String state = sql.getSQLState();
                if (state != null && state.matches("[A-Z0-9]{5}")) detail.fields.put("sql_state", state);
                detail.fields.put("sql_error_code", sql.getErrorCode());
            }
            if (current instanceof ThrowableProxy proxy && proxy.getThrowable()
                    instanceof org.springframework.util.PlaceholderResolutionException placeholder) {
                detail.code(Code.CONFIGURATION_FAILED).stage(Stage.STARTUP);
                if (CONFIG_KEYS.contains(placeholder.getPlaceholder())) {
                    detail.fields.put("config_key", placeholder.getPlaceholder());
                }
            }
            current = current.getCause();
        }
        detail.fields.put("stack", stack.substring(0, Math.min(stack.length(), 8192)));
        return detail;
    }

    public SafeDiagnostic code(Code code) { fields.put("code", code.name()); return this; }
    public SafeDiagnostic dependency(Dependency dependency) {
        fields.put("dependency", dependency.name().toLowerCase(java.util.Locale.ROOT)); return this;
    }
    public SafeDiagnostic stage(Stage stage) {
        fields.put("stage", stage.name().toLowerCase(java.util.Locale.ROOT)); return this;
    }
    public SafeDiagnostic job(String id) {
        if (id != null && UUID.matcher(id).matches()) fields.put("job_id", id.toLowerCase(java.util.Locale.ROOT));
        return this;
    }
    public SafeDiagnostic retryCount(int count) {
        if (count >= 0 && count <= 1_000_000) fields.put("retry_count", count);
        return this;
    }
    public SafeDiagnostic httpStatus(int status) {
        if (status >= 100 && status <= 599) fields.put("http_status", status);
        return this;
    }

    Map<String, Object> fields() { return new LinkedHashMap<>(fields); }
    static String token(String value) { return value != null && TOKEN.matcher(value).matches() ? value : "unknown"; }
    static String file(String value) { return value != null && FILE.matcher(value).matches() ? value : "unknown"; }

    // 평문 로깅일 때도 예외 getMessage()/toString()를 부르지 않는다.
    @Override public String toString() { return fields.toString(); }
}
