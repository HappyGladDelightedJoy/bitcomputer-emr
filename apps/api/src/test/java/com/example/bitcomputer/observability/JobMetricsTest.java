package com.example.bitcomputer.observability;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

class JobMetricsTest {
    private static final AttributeKey<String> JOB_TYPE = AttributeKey.stringKey("job_type");
    private static final AttributeKey<String> OUTCOME = AttributeKey.stringKey("outcome");
    private static final AttributeKey<String> PHASE = AttributeKey.stringKey("phase");
    private static final AttributeKey<String> REASON = AttributeKey.stringKey("reason");

    private static Attributes duration(String type, String outcome, String phase) {
        return Attributes.of(JOB_TYPE, type, OUTCOME, outcome, PHASE, phase);
    }

    @Test
    void withoutSdkEveryCallIsANoop() {
        assertThatCode(() -> {
            JobMetrics.completed("validation", "done", LocalDateTime.now(), null, LocalDateTime.now());
            JobMetrics.redelivered("validation");
            JobMetrics.resultIgnored("validation", "already_terminal");
            JobMetrics.publish("validation", "ok");
        }).doesNotThrowAnyException();
    }

    @Test
    void completedRecordsThreePhasesInSeconds() {
        LocalDateTime created = LocalDateTime.of(2026, 9, 18, 10, 0, 0);
        try (MetricCapture capture = new MetricCapture()) {
            JobMetrics.completed("certificate", "done", created, created.plusSeconds(4), created.plusSeconds(34));

            assertThat(capture.recorded("emr.async_job.duration", duration("certificate", "done", "queue_wait"))).containsExactly(4.0);
            assertThat(capture.recorded("emr.async_job.duration", duration("certificate", "done", "run"))).containsExactly(30.0);
            assertThat(capture.recorded("emr.async_job.duration", duration("certificate", "done", "total"))).containsExactly(34.0);
            assertThat(capture.boundaries("emr.async_job.duration")).containsExactlyElementsOf(JobMetrics.DURATION_BUCKETS);
        }
    }

    @Test
    void missingStartSkipsWaitAndRunButKeepsTotal() {
        LocalDateTime created = LocalDateTime.of(2026, 9, 18, 10, 0, 0);
        try (MetricCapture capture = new MetricCapture()) {
            JobMetrics.completed("validation", "failed", created, null, created.plusSeconds(2));

            assertThat(capture.recorded("emr.async_job.duration", duration("validation", "failed", "queue_wait"))).isEmpty();
            assertThat(capture.recorded("emr.async_job.duration", duration("validation", "failed", "run"))).isEmpty();
            assertThat(capture.recorded("emr.async_job.duration", duration("validation", "failed", "total"))).containsExactly(2.0);
        }
    }

    @Test
    void negativeDurationIsDropped() {
        LocalDateTime created = LocalDateTime.of(2026, 9, 18, 10, 0, 0);
        try (MetricCapture capture = new MetricCapture()) {
            JobMetrics.completed("validation", "done", created, null, created.minusSeconds(1));
            assertThat(capture.recorded("emr.async_job.duration", duration("validation", "done", "total"))).isEmpty();
        }
    }

    @Test
    void countersCarryOnlyTheirAttributes() {
        try (MetricCapture capture = new MetricCapture()) {
            JobMetrics.redelivered("validation");
            JobMetrics.redelivered("validation");
            JobMetrics.resultIgnored("certificate", "job_not_found");
            JobMetrics.publish("certificate", "failed");

            assertThat(capture.sum("emr.async_job.redelivered", Attributes.of(JOB_TYPE, "validation"))).isEqualTo(2);
            assertThat(capture.sum("emr.async_job.result_ignored",
                    Attributes.of(JOB_TYPE, "certificate", REASON, "job_not_found"))).isEqualTo(1);
            assertThat(capture.sum("emr.async_job.publish",
                    Attributes.of(JOB_TYPE, "certificate", OUTCOME, "failed"))).isEqualTo(1);
        }
    }
}
