package com.example.bitcomputer.observability;

import com.example.bitcomputer.service.AuditService;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.spi.LoggingEventBuilder;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;

import java.util.UUID;
import java.util.regex.Pattern;

/**
 * 권한 결정과 링크 검증 거부를 구조화 로그 이벤트(logger {@code emr.audit})로 남긴다.
 *
 * <ul>
 *   <li>DB {@code access_audit_log} 는 기존 {@link AuditService} 가 계속 원장이다. 이 이벤트는
 *       수집·검색용 사본이고, 원장을 대신하지 않는다.</li>
 *   <li>키 이름은 MDC 키(trace_id·span_id·trace_flags)와 logstash 표준 키(@timestamp, message,
 *       logger_name, level 등)와 겹치지 않게 한다. Spring Boot logstash 형식은 key-value 를 최상위에
 *       flat 으로 쓰고 중복을 제거하지 않아, 겹치면 같은 키가 JSON 에 두 번 나간다.</li>
 *   <li>patient_id·history_id·username·URI 는 넣지 않는다. 행위자는 역할만, 대상은 결과 코드로만 남긴다.</li>
 * </ul>
 */
public final class AuditEvents {
    public static final String LOGGER_NAME = "emr.audit";
    public static final String TYPE_AUDIT = "audit";
    public static final String TYPE_LINK_VALIDATION = "link_validation";
    public static final String REASON_OK = "OK";
    public static final String ACTOR_SYSTEM = "SYSTEM";
    static final String CORRELATION_ATTRIBUTE = AuditEvents.class.getName() + ".correlationId";
    private static final Pattern SAFE_ID = Pattern.compile("[A-Za-z0-9-]{1,64}");
    private static final Logger log = LoggerFactory.getLogger(LOGGER_NAME);

    private AuditEvents() {}

    public static void audit(String action, String outcome, String reasonCode) {
        emit(TYPE_AUDIT, action, outcome, reasonCode, currentActorRole(), null);
    }

    public static void audit(String action, String outcome, String reasonCode, String actorRole) {
        emit(TYPE_AUDIT, action, outcome, reasonCode, actorRole, null);
    }

    public static void linkDenied(String action, String reasonCode) {
        emit(TYPE_LINK_VALIDATION, action, AuditService.DENIED, reasonCode, currentActorRole(), null);
    }

    /** 사람이 아닌 메시지 소비 경로. 행위자는 SYSTEM 이고 job_id 는 형식 검사를 거친 값만 남긴다. */
    public static void linkDeniedForJob(String action, String reasonCode, String jobId) {
        emit(TYPE_LINK_VALIDATION, action, AuditService.DENIED, reasonCode, ACTOR_SYSTEM, safeId(jobId));
    }

    /** 외부에서 온 식별자가 로그·스팬에 줄바꿈이나 임의 문자열을 싣지 못하게 한다. */
    public static String safeId(String raw) {
        if (raw == null || !SAFE_ID.matcher(raw).matches()) {
            return "invalid";
        }
        return raw;
    }

    /**
     * 트레이스가 있으면 trace_id 로 스팬과 잇는다. 에이전트가 없으면 같은 요청 안의 이벤트끼리만
     * 묶이도록 요청 속성에 UUID 를 하나 두고, 요청 밖(소비자·스케줄러)이면 이벤트마다 새로 만든다.
     */
    static String correlationId() {
        SpanContext spanContext = Span.current().getSpanContext();
        if (spanContext.isValid()) {
            return spanContext.getTraceId();
        }
        RequestAttributes attributes = RequestContextHolder.getRequestAttributes();
        if (attributes == null) {
            return UUID.randomUUID().toString();
        }
        Object existing = attributes.getAttribute(CORRELATION_ATTRIBUTE, RequestAttributes.SCOPE_REQUEST);
        if (existing instanceof String id) {
            return id;
        }
        String id = UUID.randomUUID().toString();
        attributes.setAttribute(CORRELATION_ATTRIBUTE, id, RequestAttributes.SCOPE_REQUEST);
        return id;
    }

    private static String currentActorRole() {
        return AuditService.resolveActorRole(SecurityContextHolder.getContext().getAuthentication());
    }

    private static void emit(String type, String action, String outcome, String reasonCode,
                             String actorRole, String jobId) {
        try {
            LoggingEventBuilder builder = AuditService.GRANTED.equals(outcome) ? log.atInfo() : log.atWarn();
            builder = builder.addKeyValue("event_type", type)
                    .addKeyValue("action", action)
                    .addKeyValue("outcome", outcome)
                    .addKeyValue("reason_code", reasonCode)
                    .addKeyValue("correlation_id", correlationId())
                    .addKeyValue("actor_role", actorRole);
            if (jobId != null) {
                builder = builder.addKeyValue("job_id", jobId);
            }
            builder.log("{} action={} outcome={} reason_code={}", type, action, outcome, reasonCode);
        } catch (RuntimeException ignored) {
            // 감사 이벤트 로그가 실패해도 요청과 메시지 처리는 계속 간다(AuditInterceptor 와 같은 fail-open).
        }
    }
}
