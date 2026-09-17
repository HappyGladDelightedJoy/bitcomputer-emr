package com.example.bitcomputer.observability;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.LoggingEvent;
import com.example.bitcomputer.GlobalExceptionHandler;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.boot.logging.logback.StructuredLogEncoder;
import org.springframework.core.env.Environment;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.mock.env.MockEnvironment;

import java.nio.charset.StandardCharsets;
import java.sql.SQLException;

import static org.assertj.core.api.Assertions.assertThat;

class DiagnosticJsonCustomizerTest {
    private JsonNode encode(Throwable exception, Object... args) throws Exception {
        LoggerContext context = new LoggerContext();
        context.putObject(Environment.class.getName(), new MockEnvironment().withProperty(
                "logging.structured.json.customizer", "com.example.bitcomputer.observability.DiagnosticJsonCustomizer"));
        StructuredLogEncoder encoder = new StructuredLogEncoder();
        encoder.setContext(context);
        encoder.setFormat("logstash");
        encoder.start();
        LoggingEvent event = new LoggingEvent("logger", context.getLogger("application"), Level.ERROR,
                "SYNTHETIC-PATIENT-MESSAGE {}", exception, args);
        event.setCallerData(new StackTraceElement[]{new StackTraceElement("com.example.Service", "save", "Service.java", 42)});
        event.setMDCPropertyMap(java.util.Map.of("trace_id", "1234567890abcdef1234567890abcdef"));
        try {
            return new ObjectMapper().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                    .readTree(new String(encoder.encode(event), StandardCharsets.UTF_8));
        } finally {
            encoder.stop();
            context.stop();
        }
    }

    @Test
    void frameworkExceptionRetainsFramesAndSqlCodesWithoutMessagesOrPaths() throws Exception {
        SQLException sql = new SQLException("SYNTHETIC-SSN-SECRET", "23000", 1062);
        sql.setStackTrace(new StackTraceElement[]{new StackTraceElement("com.example.Repository", "save", "Repository.java", 25)});
        RuntimeException outer = new RuntimeException("SYNTHETIC-TOKEN", sql);
        JsonNode result = encode(outer);
        JsonNode detail = result.path("diagnostic");
        assertThat(detail.path("schema").asText()).isEqualTo("emr.diagnostic.v1");
        assertThat(detail.path("sql_state").asText()).isEqualTo("23000");
        assertThat(detail.path("sql_error_code").asInt()).isEqualTo(1062);
        assertThat(detail.path("stack").asText()).contains("Repository.java:25", "SQLException");
        assertThat(detail.toString()).doesNotContain("SYNTHETIC-", "SYNTHETIC-PATIENT-MESSAGE");
        assertThat(detail.path("code_file").asText()).isEqualTo("Service.java");
        assertThat(result.path("trace_id").asText()).hasSize(32);
    }

    @Test
    void typedLogArgumentPreservesCauseAndRejectsNonUuidJobIds() throws Exception {
        var error = SafeDiagnostic.error(new IllegalStateException("SYNTHETIC-SECRET"))
                .code(SafeDiagnostic.Code.JOB_FAILED).job("010-1234-5678").retryCount(2);
        JsonNode detail = encode(null, error).path("diagnostic");
        assertThat(detail.path("code").asText()).isEqualTo("JOB_FAILED");
        assertThat(detail.path("retry_count").asInt()).isEqualTo(2);
        assertThat(detail.has("job_id")).isFalse();
        assertThat(detail.path("error_type").asText()).isEqualTo("java.lang.IllegalStateException");
        assertThat(detail.toString()).doesNotContain("SYNTHETIC-SECRET");
    }

    @Test
    void safeJobIdIsKeptAndCyclesAreBounded() throws Exception {
        RuntimeException one = new RuntimeException("SYNTHETIC-ONE");
        RuntimeException two = new RuntimeException("SYNTHETIC-TWO");
        one.initCause(two);
        two.initCause(one);
        String job = "32443676-5a17-4a42-9a4f-559ceba972d3";
        JsonNode detail = encode(null, SafeDiagnostic.error(one).job(job)).path("diagnostic");
        assertThat(detail.path("job_id").asText()).isEqualTo(job);
        assertThat(detail.path("stack").asText().length()).isLessThanOrEqualTo(8192);
        assertThat(detail.toString()).doesNotContain("SYNTHETIC-");
    }

    @Test
    void rawMapArgumentCannotCreateDiagnosticFields() throws Exception {
        JsonNode detail = encode(null, java.util.Map.of("stack", "SYNTHETIC-SECRET")).path("diagnostic");
        assertThat(detail.toString()).doesNotContain("SYNTHETIC-");
        assertThat(detail.path("code").asText()).isEqualTo("APP_LOG");
    }

    @Test
    void missingConfigurationReportsOnlyAnApprovedKey() throws Exception {
        var properties = new org.springframework.util.PropertyPlaceholderHelper("${", "}", null, false);
        Throwable missing;
        try {
            properties.replacePlaceholders("${DB_PASSWORD}", name -> null);
            throw new AssertionError("expected missing property");
        } catch (org.springframework.util.PlaceholderResolutionException exception) {
            missing = exception;
        }
        JsonNode detail = encode(missing).path("diagnostic");
        assertThat(detail.path("config_key").asText()).isEqualTo("DB_PASSWORD");
        assertThat(detail.path("code").asText()).isEqualTo("CONFIGURATION_FAILED");
        assertThat(detail.has("message")).isFalse();
        try {
            properties.replacePlaceholders("${SYNTHETIC_SECRET_KEY}", name -> null);
        } catch (org.springframework.util.PlaceholderResolutionException exception) {
            assertThat(encode(exception).path("diagnostic").has("config_key")).isFalse();
        }
    }

    @Test
    void dbHandlerEmitsTheDiagnosticContractAndKeepsItsHttpResponse() {
        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(GlobalExceptionHandler.class);
        var appender = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        try {
            var response = new GlobalExceptionHandler().handleDataIntegrityViolation(
                    new DataIntegrityViolationException("SYNTHETIC-SECRET", new SQLException("SYNTHETIC-SSN", "23000", 1062)));
            assertThat(response.getStatusCode().value()).isEqualTo(409);
            var detail = (SafeDiagnostic) appender.list.getFirst().getArgumentArray()[0];
            assertThat(detail.fields()).containsEntry("code", "DB_CONSTRAINT").containsEntry("sql_state", "23000")
                    .containsEntry("sql_error_code", 1062).containsEntry("stage", "save");
            assertThat(detail.toString()).doesNotContain("SYNTHETIC-");
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    @Test
    void startupListenerIsRegisteredBeforeBeansAreCreated() {
        assertThat(org.springframework.core.io.support.SpringFactoriesLoader.loadFactoryNames(
                org.springframework.context.ApplicationListener.class, getClass().getClassLoader()))
                .contains(StartupFailureDiagnostics.class.getName());
    }
}
