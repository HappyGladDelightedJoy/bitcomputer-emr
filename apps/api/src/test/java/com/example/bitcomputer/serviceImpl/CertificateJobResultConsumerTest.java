package com.example.bitcomputer.serviceImpl;

import com.example.bitcomputer.Repository.CertificateJobRepository;
import com.example.bitcomputer.entity.CertificateJob;
import com.example.bitcomputer.entity.CertificateJobStatus;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class CertificateJobResultConsumerTest {

    private CertificateJobRepository repository;
    private CertificateJobResultConsumer consumer;
    private CertificateJob job;

    @BeforeEach
    void setUp() {
        repository = mock(CertificateJobRepository.class);
        consumer = new CertificateJobResultConsumer(repository, new ObjectMapper());
        job = new CertificateJob();
        job.setJobId("j-1");
        job.setRequestedBy("doctor1");
        job.setStatus(CertificateJobStatus.PENDING);
        job.setRequestPayloadJson("{\"history_id\":42,\"diagnosis_kind\":\"최종 진단\",\"symptom_detail\":\"기침\","
                + "\"diagnoses\":[{\"code\":\"P1\",\"name\":\"타이레놀\",\"dose\":1,\"time\":1,\"days\":1}]}");
        when(repository.findByJobId("j-1")).thenReturn(Optional.of(job));
        when(repository.save(any())).thenAnswer(inv -> inv.getArgument(0));
    }

    private Map<String, Object> msg(String status) {
        Map<String, Object> m = new HashMap<>();
        m.put("jobId", "j-1");
        m.put("status", status);
        return m;
    }

    @Test
    void runningSetsStartedAt() {
        consumer.consume(msg("RUNNING"));
        assertThat(job.getStatus()).isEqualTo(CertificateJobStatus.RUNNING);
        assertThat(job.getStartedAt()).isNotNull();
    }

    @Test
    void doneStoresTextStatusAndVerification() {
        Map<String, Object> m = msg("DONE");
        m.put("result", Map.of("medicalCertificate", "소견", "llmStatus", "real",
                "verification", Map.of("status", "passed")));
        consumer.consume(m);
        assertThat(job.getStatus()).isEqualTo(CertificateJobStatus.DONE);
        assertThat(job.getMedicalCertificate()).isEqualTo("소견");
        assertThat(job.getLlmStatus()).isEqualTo("real");
        assertThat(job.getVerificationJson()).contains("passed");
        assertThat(job.getCompletedAt()).isNotNull();
        assertThat(job.getLastError()).isNull();
    }

    @Test
    void doneWithBlankTextFallsBackToTemplate() {
        Map<String, Object> m = msg("DONE");
        m.put("result", Map.of("medicalCertificate", "   ", "llmStatus", "real",
                "verification", Map.of("status", "passed")));
        consumer.consume(m);
        assertThat(job.getStatus()).isEqualTo(CertificateJobStatus.DONE);
        assertThat(job.getLlmStatus()).isEqualTo("fallback");
        assertThat(job.getMedicalCertificate()).contains("타이레놀");
        assertThat(job.getVerificationJson()).isNull();
    }

    @Test
    void doneWithUnserializableVerificationStillCompletes() {
        // new Object() has no bean properties, and FAIL_ON_EMPTY_BEANS is on by default,
        // so Jackson throws InvalidDefinitionException (a JsonProcessingException) for it.
        Map<String, Object> m = msg("DONE");
        m.put("result", Map.of("medicalCertificate", "소견", "llmStatus", "real",
                "verification", new Object()));
        consumer.consume(m);
        assertThat(job.getStatus()).isEqualTo(CertificateJobStatus.DONE);
        assertThat(job.getMedicalCertificate()).isEqualTo("소견");
        assertThat(job.getVerificationJson()).isNull();
    }

    @Test
    void doneWithoutResultIsFailed() {
        consumer.consume(msg("DONE"));
        assertThat(job.getStatus()).isEqualTo(CertificateJobStatus.FAILED);
        assertThat(job.getLastError()).isNotBlank();
    }

    @Test
    void failedStoresError() {
        Map<String, Object> m = msg("FAILED");
        m.put("error", "gateway timeout");
        consumer.consume(m);
        assertThat(job.getStatus()).isEqualTo(CertificateJobStatus.FAILED);
        assertThat(job.getLastError()).isEqualTo("gateway timeout");
        assertThat(job.getCompletedAt()).isNotNull();
    }

    @Test
    void lateRunningAfterDoneIsIgnored() {
        job.setStatus(CertificateJobStatus.DONE);
        job.setCompletedAt(LocalDateTime.now());
        consumer.consume(msg("RUNNING"));
        assertThat(job.getStatus()).isEqualTo(CertificateJobStatus.DONE);
        verify(repository, never()).save(any());
    }

    @Test
    void lateFailedAfterDoneIsIgnored() {
        job.setStatus(CertificateJobStatus.DONE);
        job.setCompletedAt(LocalDateTime.now());
        Map<String, Object> m = msg("FAILED");
        m.put("error", "gateway timeout");
        consumer.consume(m);
        assertThat(job.getStatus()).isEqualTo(CertificateJobStatus.DONE);
        verify(repository, never()).save(any());
    }

    @Test
    void unknownStatusIsIgnored() {
        consumer.consume(msg("WEIRD"));
        assertThat(job.getStatus()).isEqualTo(CertificateJobStatus.PENDING);
        verify(repository, never()).save(any());
    }

    @Test
    void unknownJobIsIgnored() {
        when(repository.findByJobId("nope")).thenReturn(Optional.empty());
        Map<String, Object> m = msg("DONE");
        m.put("jobId", "nope");
        consumer.consume(m);
        verify(repository, never()).save(any());
    }
}
