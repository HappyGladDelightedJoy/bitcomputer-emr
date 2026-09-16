package com.example.bitcomputer.observability;

import io.opentelemetry.api.trace.Span;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class BusinessSpanTest {

    @Test
    void withoutCurrentSpanEveryCallIsANoop() {
        assertThat(Span.current().getSpanContext().isValid()).isFalse();

        assertThatCode(() -> {
            BusinessSpan.operation("patient.lookup");
            BusinessSpan.success();
            BusinessSpan.failure("PATIENT_NOT_FOUND");
            BusinessSpan.actorRole("DOCTOR");
            BusinessSpan.itemCount(3);
            BusinessSpan.job("validation", "j-1");
            BusinessSpan.jobStatus("PENDING");
        }).doesNotThrowAnyException();
    }

    @Test
    void recordsEveryKeyOnTheCurrentSpan() {
        RecordingSpan span = new RecordingSpan();
        try (Scope s = Context.root().with(span).makeCurrent()) {
            BusinessSpan.operation("patient.list");
            BusinessSpan.failure("PATIENT_NOT_FOUND");
            BusinessSpan.actorRole("NURSE");
            BusinessSpan.itemCount(12);
            BusinessSpan.job("certificate", "0b9d4c1e-5a2f-4c55-9d7e-3f1a2b3c4d5e");
            BusinessSpan.jobStatus("RUNNING");
        }

        assertThat(span.attributes)
                .containsEntry("emr.operation", "patient.list")
                .containsEntry("emr.outcome", "failure")
                .containsEntry("emr.reason_code", "PATIENT_NOT_FOUND")
                .containsEntry("emr.actor.role", "NURSE")
                .containsEntry("emr.item.count", 12L)
                .containsEntry("emr.job.type", "certificate")
                .containsEntry("emr.job.id", "0b9d4c1e-5a2f-4c55-9d7e-3f1a2b3c4d5e")
                .containsEntry("emr.job.status", "RUNNING")
                .hasSize(8);
        assertThat(span.attributes.get("emr.item.count")).isInstanceOf(Long.class);
    }

    @Test
    void successOverwritesOutcome() {
        RecordingSpan span = new RecordingSpan();
        try (Scope s = Context.root().with(span).makeCurrent()) {
            BusinessSpan.success();
        }
        assertThat(span.attributes).containsEntry("emr.outcome", "success");
    }

    @Test
    void jobIdOutsideTheSafePatternIsReplaced() {
        RecordingSpan span = new RecordingSpan();
        try (Scope s = Context.root().with(span).makeCurrent()) {
            BusinessSpan.job("validation", "bad id\n");
        }
        assertThat(span.attributes).containsEntry("emr.job.id", "invalid");
    }

    @Test
    void everyKeyIsInTheEmrNamespace() {
        RecordingSpan span = new RecordingSpan();
        try (Scope s = Context.root().with(span).makeCurrent()) {
            BusinessSpan.operation("user.login");
            BusinessSpan.failure("INVALID_CREDENTIALS");
            BusinessSpan.actorRole("ANONYMOUS");
            BusinessSpan.itemCount(1);
            BusinessSpan.job("validation", "j-1");
            BusinessSpan.jobStatus("DONE");
        }
        assertThat(span.attributes.keySet()).isNotEmpty().allMatch(key -> key.startsWith("emr."));
    }

    /**
     * SDK 가 클래스패스에 들어오면 Boot 의 OpenTelemetry 자동 구성이 에이전트와 별개인 두 번째 SDK 를 띄운다.
     * 앱은 API 만 가진다.
     */
    @Test
    void openTelemetrySdkIsNotOnTheClasspath() {
        assertThatThrownBy(() -> Class.forName("io.opentelemetry.sdk.OpenTelemetrySdk"))
                .isInstanceOf(ClassNotFoundException.class);
    }
}
