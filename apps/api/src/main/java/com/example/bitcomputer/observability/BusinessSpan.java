package com.example.bitcomputer.observability;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.Span;

/**
 * 업무 의미를 스팬 속성으로 남긴다.
 *
 * <ul>
 *   <li>OTel 자바 에이전트가 만든 현재 스팬(HTTP 서버, RabbitMQ 소비 등)에 속성만 붙인다.</li>
 *   <li>에이전트가 없으면 {@code Span.current()} 가 무효 스팬이라 no-op 이다. 앱에는 API 만 있고
 *       SDK 가 없으므로 compose·DR·테스트에서는 아무 일도 하지 않는다.</li>
 *   <li>새 스팬을 만들지 않고 스팬 이름도 바꾸지 않는다. 이름은 에이전트의 {@code http.route} 규칙을 따른다.</li>
 *   <li>4xx 에 스팬 상태 ERROR 를 넣지 않는다. 거부·없음은 {@link #failure(String)} 의 속성으로만 구분한다.
 *       ERROR 는 에이전트가 5xx·예외에만 붙인다.</li>
 *   <li>환자 식별자(patient_id·이름·주민번호)와 username 을 넣지 않는다. 행위자는 역할만 남긴다.</li>
 * </ul>
 */
public final class BusinessSpan {
    public static final AttributeKey<String> OPERATION = AttributeKey.stringKey("emr.operation");
    public static final AttributeKey<String> OUTCOME = AttributeKey.stringKey("emr.outcome");
    public static final AttributeKey<String> REASON_CODE = AttributeKey.stringKey("emr.reason_code");
    public static final AttributeKey<String> ACTOR_ROLE = AttributeKey.stringKey("emr.actor.role");
    public static final AttributeKey<Long> ITEM_COUNT = AttributeKey.longKey("emr.item.count");
    public static final AttributeKey<String> JOB_TYPE = AttributeKey.stringKey("emr.job.type");
    public static final AttributeKey<String> JOB_ID = AttributeKey.stringKey("emr.job.id");
    public static final AttributeKey<String> JOB_STATUS = AttributeKey.stringKey("emr.job.status");

    private BusinessSpan() {}

    public static void operation(String name) {
        Span.current().setAttribute(OPERATION, name);
    }

    public static void success() {
        Span.current().setAttribute(OUTCOME, "success");
    }

    public static void failure(String reasonCode) {
        Span span = Span.current();
        span.setAttribute(OUTCOME, "failure");
        span.setAttribute(REASON_CODE, reasonCode);
    }

    public static void actorRole(String role) {
        Span.current().setAttribute(ACTOR_ROLE, role);
    }

    public static void itemCount(long count) {
        Span.current().setAttribute(ITEM_COUNT, count);
    }

    public static void job(String type, String jobId) {
        Span span = Span.current();
        span.setAttribute(JOB_TYPE, type);
        // 메시지로 들어온 jobId 는 믿지 않는다 - 형식이 아니면 값 대신 invalid 를 남긴다.
        span.setAttribute(JOB_ID, AuditEvents.safeId(jobId));
    }

    public static void jobStatus(String status) {
        Span.current().setAttribute(JOB_STATUS, status);
    }
}
