package com.example.bitcomputer.serviceImpl;

import com.example.bitcomputer.Repository.ValidationJobRepository;
import com.example.bitcomputer.Repository.ValidationResultRepository;
import com.example.bitcomputer.entity.ValidationJob;
import com.example.bitcomputer.entity.ValidationJobStatus;
import com.example.bitcomputer.entity.ValidationResult;
import com.example.bitcomputer.observability.MetricCapture;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ValidationJobResultConsumerTest {
    private static final AttributeKey<String> JOB_TYPE = AttributeKey.stringKey("job_type");
    private static final AttributeKey<String> REASON = AttributeKey.stringKey("reason");
    private static final AttributeKey<String> OUTCOME = AttributeKey.stringKey("outcome");
    private static final AttributeKey<String> PHASE = AttributeKey.stringKey("phase");

    private ValidationJobRepository jobs;
    private ValidationResultRepository results;
    private ValidationJobResultConsumer consumer;
    private ValidationJob job;

    @BeforeEach
    void setUp() {
        jobs = mock(ValidationJobRepository.class);
        results = mock(ValidationResultRepository.class);
        consumer = new ValidationJobResultConsumer(jobs, results, new ObjectMapper());
        job = new ValidationJob();
        job.setJobId("v-1");
        job.setHistoryId(42);
        job.setStatus(ValidationJobStatus.PENDING);
        job.setCreatedAt(LocalDateTime.of(2026, 9, 18, 10, 0, 0));
        when(jobs.findByJobIdForUpdate("v-1")).thenReturn(Optional.of(job));
        when(jobs.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(results.save(any())).thenAnswer(inv -> {
            ValidationResult r = inv.getArgument(0);
            r.setId(7L);
            return r;
        });
    }

    private Map<String, Object> msg(String status) {
        Map<String, Object> m = new HashMap<>();
        m.put("jobId", "v-1");
        m.put("status", status);
        return m;
    }

    private Map<String, Object> done() {
        Map<String, Object> m = msg("DONE");
        m.put("result", Map.of("overallStatus", "PASS", "summary", "ok"));
        return m;
    }

    @Test
    void consumeIsTransactional() throws NoSuchMethodException {
        assertThat(ValidationJobResultConsumer.class.getMethod("consume", Map.class)
                .isAnnotationPresent(Transactional.class)).isTrue();
    }

    @Test
    void duplicateDoneInsertsOneResult() {
        try (MetricCapture capture = new MetricCapture()) {
            consumer.consume(done());
            consumer.consume(done());

            verify(results, times(1)).save(any());
            assertThat(job.getStatus()).isEqualTo(ValidationJobStatus.DONE);
            assertThat(job.getResultId()).isEqualTo(7L);
            assertThat(capture.sum("emr.async_job.result_ignored",
                    Attributes.of(JOB_TYPE, "validation", REASON, "already_terminal"))).isEqualTo(1);
        }
    }

    @Test
    void lateRunningDoesNotReopenFinishedJob() {
        consumer.consume(done());
        consumer.consume(msg("RUNNING"));
        assertThat(job.getStatus()).isEqualTo(ValidationJobStatus.DONE);
    }

    @Test
    void unknownJobIsDroppedWithoutException() {
        when(jobs.findByJobIdForUpdate("v-404")).thenReturn(Optional.empty());
        Map<String, Object> m = msg("DONE");
        m.put("jobId", "v-404");
        try (MetricCapture capture = new MetricCapture()) {
            assertThatCode(() -> consumer.consume(m)).doesNotThrowAnyException();
            verify(results, never()).save(any());
            assertThat(capture.sum("emr.async_job.result_ignored",
                    Attributes.of(JOB_TYPE, "validation", REASON, "job_not_found"))).isEqualTo(1);
        }
    }

    @Test
    void outOfContractStatusIsDropped() {
        try (MetricCapture capture = new MetricCapture()) {
            consumer.consume(msg("PAUSED"));
            assertThat(job.getStatus()).isEqualTo(ValidationJobStatus.PENDING);
            assertThat(capture.sum("emr.async_job.result_ignored",
                    Attributes.of(JOB_TYPE, "validation", REASON, "out_of_contract"))).isEqualTo(1);
        }
    }

    @Test
    void redeliveredRunningIsCounted() {
        Map<String, Object> m = msg("RUNNING");
        m.put("redelivered", true);
        try (MetricCapture capture = new MetricCapture()) {
            consumer.consume(m);
            consumer.consume(msg("RUNNING"));
            assertThat(capture.sum("emr.async_job.redelivered", Attributes.of(JOB_TYPE, "validation"))).isEqualTo(1);
        }
    }

    @Test
    void doneRecordsDuration() {
        try (MetricCapture capture = new MetricCapture()) {
            consumer.consume(msg("RUNNING"));
            consumer.consume(done());
            assertThat(capture.recorded("emr.async_job.duration",
                    Attributes.of(JOB_TYPE, "validation", OUTCOME, "done", PHASE, "total"))).isNotEmpty();
        }
    }

    @Test
    void failedRecordsDurationWithFailedOutcome() {
        try (MetricCapture capture = new MetricCapture()) {
            consumer.consume(msg("FAILED"));
            assertThat(job.getStatus()).isEqualTo(ValidationJobStatus.FAILED);
            assertThat(capture.recorded("emr.async_job.duration",
                    Attributes.of(JOB_TYPE, "validation", OUTCOME, "failed", PHASE, "total"))).isNotEmpty();
        }
    }

    @Test
    void redeliveredRunningAfterDoneCountsBothRedeliveredAndIgnored() {
        try (MetricCapture capture = new MetricCapture()) {
            consumer.consume(done());
            Map<String, Object> m = msg("RUNNING");
            m.put("redelivered", true);
            consumer.consume(m);

            assertThat(capture.sum("emr.async_job.redelivered", Attributes.of(JOB_TYPE, "validation"))).isEqualTo(1);
            assertThat(capture.sum("emr.async_job.result_ignored",
                    Attributes.of(JOB_TYPE, "validation", REASON, "already_terminal"))).isEqualTo(1);
        }
    }

    @Test
    void secondRunningDoesNotChangeStartedAt() {
        consumer.consume(msg("RUNNING"));
        LocalDateTime first = job.getStartedAt();
        assertThat(first).isNotNull();

        consumer.consume(msg("RUNNING"));

        assertThat(job.getStartedAt()).isEqualTo(first);
    }
}
