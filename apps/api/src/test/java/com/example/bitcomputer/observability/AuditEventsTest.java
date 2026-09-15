package com.example.bitcomputer.observability;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import com.example.bitcomputer.service.AuditService;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.boot.logging.logback.StructuredLogEncoder;
import org.springframework.core.env.Environment;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static com.example.bitcomputer.observability.AuditEventCapture.kv;
import static org.assertj.core.api.Assertions.assertThat;

class AuditEventsTest {

    @Test
    void deniedIsWarnGrantedIsInfoWithSixKeys() {
        try (AuditEventCapture capture = new AuditEventCapture()) {
            AuditEvents.audit("PATIENT_VIEW", AuditService.DENIED, "HTTP_404", "DOCTOR");
            AuditEvents.audit("PATIENT_VIEW", AuditService.GRANTED, AuditEvents.REASON_OK, "DOCTOR");

            List<ILoggingEvent> events = capture.events();
            assertThat(events).hasSize(2);

            ILoggingEvent denied = events.get(0);
            assertThat(denied.getLevel()).isEqualTo(Level.WARN);
            assertThat(denied.getLoggerName()).isEqualTo("emr.audit");
            assertThat(denied.getKeyValuePairs()).hasSize(6);
            assertThat(kv(denied, "event_type")).isEqualTo("audit");
            assertThat(kv(denied, "action")).isEqualTo("PATIENT_VIEW");
            assertThat(kv(denied, "outcome")).isEqualTo("DENIED");
            assertThat(kv(denied, "reason_code")).isEqualTo("HTTP_404");
            assertThat(kv(denied, "correlation_id")).isNotBlank();
            assertThat(kv(denied, "actor_role")).isEqualTo("DOCTOR");
            assertThat(kv(denied, "job_id")).isNull();

            assertThat(events.get(1).getLevel()).isEqualTo(Level.INFO);
            assertThat(kv(events.get(1), "outcome")).isEqualTo("GRANTED");
            assertThat(kv(events.get(1), "reason_code")).isEqualTo("OK");
        }
    }

    @Test
    void correlationIdIsTheTraceIdInsideASpan() {
        try (AuditEventCapture capture = new AuditEventCapture();
             Scope s = Context.root().with(new RecordingSpan()).makeCurrent()) {
            AuditEvents.audit("LOGIN", AuditService.DENIED, "INVALID_CREDENTIALS", "ANONYMOUS");

            assertThat(kv(capture.events().get(0), "correlation_id")).isEqualTo(RecordingSpan.TRACE_ID);
        }
    }

    @Test
    void withoutATraceEventsOfOneRequestShareACorrelationId() {
        try (AuditEventCapture capture = new AuditEventCapture()) {
            RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(new MockHttpServletRequest()));
            try {
                AuditEvents.linkDenied("HISTORY_DIAGNOSES_SET", "HISTORY_NOT_FOUND");
                AuditEvents.audit("PRESCRIPTION_CREATE", AuditService.DENIED, "HTTP_404", "DOCTOR");
            } finally {
                RequestContextHolder.resetRequestAttributes();
            }
            List<ILoggingEvent> events = capture.events();
            assertThat(kv(events.get(0), "correlation_id")).isEqualTo(kv(events.get(1), "correlation_id"));
        }
    }

    @Test
    void withoutATraceOrRequestEveryEventGetsItsOwnCorrelationId() {
        try (AuditEventCapture capture = new AuditEventCapture()) {
            AuditEvents.audit("LOGIN", AuditService.DENIED, "INVALID_CREDENTIALS", "ANONYMOUS");
            AuditEvents.audit("LOGIN", AuditService.DENIED, "INVALID_CREDENTIALS", "ANONYMOUS");

            List<ILoggingEvent> events = capture.events();
            assertThat(kv(events.get(0), "correlation_id")).isNotEqualTo(kv(events.get(1), "correlation_id"));
        }
    }

    @Test
    void linkDeniedForJobIsASystemLinkValidationWithJobId() {
        try (AuditEventCapture capture = new AuditEventCapture()) {
            AuditEvents.linkDeniedForJob("VALIDATION_JOB_RESULT", "JOB_NOT_FOUND", "j-1");

            ILoggingEvent event = capture.events().get(0);
            assertThat(event.getLevel()).isEqualTo(Level.WARN);
            assertThat(kv(event, "event_type")).isEqualTo("link_validation");
            assertThat(kv(event, "outcome")).isEqualTo("DENIED");
            assertThat(kv(event, "reason_code")).isEqualTo("JOB_NOT_FOUND");
            assertThat(kv(event, "actor_role")).isEqualTo("SYSTEM");
            assertThat(kv(event, "job_id")).isEqualTo("j-1");
            assertThat(event.getKeyValuePairs()).hasSize(7);
        }
    }

    @Test
    void jobIdFromAMessageIsReplacedWhenItIsNotAnId() {
        try (AuditEventCapture capture = new AuditEventCapture()) {
            AuditEvents.linkDeniedForJob("CERTIFICATE_JOB_RESULT", "JOB_NOT_FOUND", "x\ny");

            assertThat(kv(capture.events().get(0), "job_id")).isEqualTo("invalid");
        }
        assertThat(AuditEvents.safeId(null)).isEqualTo("invalid");
        assertThat(AuditEvents.safeId("a".repeat(65))).isEqualTo("invalid");
        assertThat(AuditEvents.safeId("0b9d4c1e-5a2f-4c55-9d7e-3f1a2b3c4d5e")).isEqualTo("0b9d4c1e-5a2f-4c55-9d7e-3f1a2b3c4d5e");
    }

    /**
     * 배포가 켜는 logstash 형식에서 키가 최상위에 한 번씩만 나가는지 본다.
     * MDC 의 trace_id 와 이벤트 키가 겹치면 STRICT_DUPLICATE_DETECTION 이 파싱을 실패시킨다.
     */
    @Test
    void logstashJsonHasTopLevelKeysWithoutDuplicates() throws Exception {
        LoggerContext encoderContext = new LoggerContext();
        encoderContext.putObject(Environment.class.getName(), new MockEnvironment());
        StructuredLogEncoder encoder = new StructuredLogEncoder();
        encoder.setContext(encoderContext);
        encoder.setFormat("logstash");
        encoder.start();

        String json;
        try (AuditEventCapture capture = new AuditEventCapture();
             Scope s = Context.root().with(new RecordingSpan()).makeCurrent()) {
            MDC.put("trace_id", RecordingSpan.TRACE_ID);
            try {
                AuditEvents.audit("LOGIN", AuditService.DENIED, "INVALID_CREDENTIALS", "ANONYMOUS");
                // MDC 는 이벤트가 처음 읽을 때 붙는다. 지우기 전에 인코딩한다.
                json = new String(encoder.encode(capture.events().get(0)), StandardCharsets.UTF_8);
            } finally {
                MDC.clear();
            }
        } finally {
            encoder.stop();
        }

        JsonNode node = new ObjectMapper()
                .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                .readTree(json);
        assertThat(node.has("@timestamp")).isTrue();
        assertThat(node.get("level").asText()).isEqualTo("WARN");
        assertThat(node.get("logger_name").asText()).isEqualTo("emr.audit");
        assertThat(node.get("message").asText()).isEqualTo("audit action=LOGIN outcome=DENIED reason_code=INVALID_CREDENTIALS");
        assertThat(node.get("trace_id").asText()).isEqualTo(RecordingSpan.TRACE_ID);
        assertThat(node.get("event_type").asText()).isEqualTo("audit");
        assertThat(node.get("action").asText()).isEqualTo("LOGIN");
        assertThat(node.get("outcome").asText()).isEqualTo("DENIED");
        assertThat(node.get("reason_code").asText()).isEqualTo("INVALID_CREDENTIALS");
        assertThat(node.get("correlation_id").asText()).isEqualTo(RecordingSpan.TRACE_ID);
        assertThat(node.get("actor_role").asText()).isEqualTo("ANONYMOUS");
    }

    @Test
    void actorRoleComesFromTheSecurityContext() {
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                "nurse.park", null, List.of(new SimpleGrantedAuthority("ROLE_NURSE"))));
        try (AuditEventCapture capture = new AuditEventCapture()) {
            AuditEvents.audit("PATIENT_VIEW", AuditService.GRANTED, AuditEvents.REASON_OK);
            AuditEvents.linkDenied("HISTORY_DISEASES_VIEW", "EMPLOYEE_NOT_HISTORY_OWNER");

            assertThat(capture.events()).extracting(event -> kv(event, "actor_role"))
                    .containsExactly("NURSE", "NURSE");
            assertThat(capture.events()).allSatisfy(event -> assertThat(event.getKeyValuePairs())
                    .noneMatch(pair -> String.valueOf(pair.value).contains("nurse.park")));
        } finally {
            SecurityContextHolder.clearContext();
        }
    }
}
