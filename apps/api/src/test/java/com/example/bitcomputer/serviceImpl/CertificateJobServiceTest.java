package com.example.bitcomputer.serviceImpl;

import com.example.bitcomputer.Repository.CertificateJobRepository;
import com.example.bitcomputer.entity.CertificateJob;
import com.example.bitcomputer.entity.CertificateJobStatus;
import com.example.bitcomputer.model.CertificateAgentRequest;
import com.example.bitcomputer.model.CertificateJobDTO;
import com.example.bitcomputer.model.CertificateJobStartResponseDTO;
import com.example.bitcomputer.observability.MetricCapture;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import jakarta.persistence.EntityNotFoundException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.amqp.AmqpException;
import org.springframework.amqp.rabbit.core.RabbitTemplate;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class CertificateJobServiceTest {

    private CertificateJobRepository repository;
    private RabbitTemplate rabbitTemplate;
    private CertificateJobService service;

    @BeforeEach
    void setUp() {
        repository = mock(CertificateJobRepository.class);
        rabbitTemplate = mock(RabbitTemplate.class);
        when(repository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        service = new CertificateJobService(repository, rabbitTemplate, new ObjectMapper(),
                "certificate.document.request");
    }

    private CertificateAgentRequest request(Integer historyId) {
        return CertificateAgentRequest.builder()
                .historyId(historyId)
                .certificateType("GENERAL")
                .patientName("홍길동")
                .patientAge(36)
                .patientGender("M")
                .entryDate("2026-09-04")
                .symptomDetail("기침")
                .diagnosisKind("최종 진단")
                .purpose("제출용")
                .diseases(List.of())
                .diagnoses(List.of())
                .build();
    }

    @Test
    void startSavesPendingRowAndPublishesPayload() {
        CertificateJobStartResponseDTO out = service.start(request(42), "doctor1");

        assertThat(out.getStatus()).isEqualTo(CertificateJobStatus.PENDING);
        assertThat(out.getHistoryId()).isEqualTo(42);
        assertThat(out.getJobId()).isNotBlank();

        ArgumentCaptor<CertificateJob> saved = ArgumentCaptor.forClass(CertificateJob.class);
        verify(repository).save(saved.capture());
        assertThat(saved.getValue().getRequestedBy()).isEqualTo("doctor1");
        assertThat(saved.getValue().getCertificateType()).isEqualTo("GENERAL");
        assertThat(saved.getValue().getRequestPayloadJson()).contains("\"history_id\":42");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> payload = ArgumentCaptor.forClass(Map.class);
        verify(rabbitTemplate).convertAndSend(eq("certificate.document.request"), payload.capture());
        assertThat(payload.getValue().get("jobId")).isEqualTo(out.getJobId());
        assertThat(payload.getValue().get("historyId")).isEqualTo(42);
        @SuppressWarnings("unchecked")
        Map<String, Object> req = (Map<String, Object>) payload.getValue().get("request");
        assertThat(req.get("certificate_type")).isEqualTo("GENERAL");
        assertThat(req.get("patient_name")).isEqualTo("홍길동");
    }

    @Test
    void startWithHistoryZeroStoresNullHistoryId() {
        CertificateJobStartResponseDTO out = service.start(request(0), "doctor1");
        assertThat(out.getHistoryId()).isNull();
    }

    @Test
    void getForUserReturnsResultWhenDone() {
        CertificateJob job = new CertificateJob();
        job.setJobId("j-1");
        job.setRequestedBy("doctor1");
        job.setHistoryId(42);
        job.setStatus(CertificateJobStatus.DONE);
        job.setMedicalCertificate("소견");
        job.setLlmStatus("real");
        job.setVerificationJson("{\"status\":\"passed\"}");
        when(repository.findByJobId("j-1")).thenReturn(Optional.of(job));

        CertificateJobDTO dto = service.getForUser("j-1", "doctor1");

        assertThat(dto.getStatus()).isEqualTo(CertificateJobStatus.DONE);
        assertThat(dto.getResult()).containsEntry("medicalCertificate", "소견");
        assertThat(dto.getResult()).containsEntry("llmStatus", "real");
        assertThat(dto.getResult()).containsEntry("verification", Map.of("status", "passed"));
    }

    @Test
    void getForUserHidesOtherUsersJob() {
        CertificateJob job = new CertificateJob();
        job.setJobId("j-1");
        job.setRequestedBy("doctor1");
        when(repository.findByJobId("j-1")).thenReturn(Optional.of(job));

        assertThatThrownBy(() -> service.getForUser("j-1", "nurse2"))
                .isInstanceOf(EntityNotFoundException.class);
    }

    @Test
    void getForUserPendingHasNoResult() {
        CertificateJob job = new CertificateJob();
        job.setJobId("j-1");
        job.setRequestedBy("doctor1");
        job.setStatus(CertificateJobStatus.PENDING);
        when(repository.findByJobId("j-1")).thenReturn(Optional.of(job));

        assertThat(service.getForUser("j-1", "doctor1").getResult()).isNull();
    }

    @Test
    void findLlmStatusOnlyForDoneJobs() {
        CertificateJob done = new CertificateJob();
        done.setJobId("d");
        done.setStatus(CertificateJobStatus.DONE);
        done.setLlmStatus("stub");
        done.setRequestedBy("doctor1");
        CertificateJob failed = new CertificateJob();
        failed.setJobId("f");
        failed.setStatus(CertificateJobStatus.FAILED);
        failed.setLlmStatus("real");
        failed.setRequestedBy("doctor1");
        CertificateJob blank = new CertificateJob();
        blank.setJobId("b");
        blank.setStatus(CertificateJobStatus.DONE);
        blank.setLlmStatus("  ");
        blank.setRequestedBy("doctor1");
        when(repository.findByJobId("d")).thenReturn(Optional.of(done));
        when(repository.findByJobId("f")).thenReturn(Optional.of(failed));
        when(repository.findByJobId("b")).thenReturn(Optional.of(blank));
        when(repository.findByJobId("x")).thenReturn(Optional.empty());

        assertThat(service.findLlmStatus("d", "doctor1")).contains("stub");
        assertThat(service.findLlmStatus("f", "doctor1")).isEmpty();
        assertThat(service.findLlmStatus("b", "doctor1")).isEmpty();
        assertThat(service.findLlmStatus("x", "doctor1")).isEmpty();
        assertThat(service.findLlmStatus(null, "doctor1")).isEmpty();
        assertThat(service.findLlmStatus("d", "nurse2")).isEmpty();
    }

    @Test
    void publishOutcomeIsCounted() {
        try (MetricCapture capture = new MetricCapture()) {
            service.start(request(42), "doctor1");
            doThrow(new AmqpException("down")).when(rabbitTemplate).convertAndSend(anyString(), any(Object.class));
            assertThatThrownBy(() -> service.start(request(42), "doctor1")).isInstanceOf(AmqpException.class);

            AttributeKey<String> type = AttributeKey.stringKey("job_type");
            AttributeKey<String> outcome = AttributeKey.stringKey("outcome");
            assertThat(capture.sum("emr.async_job.publish", Attributes.of(type, "certificate", outcome, "ok"))).isEqualTo(1);
            assertThat(capture.sum("emr.async_job.publish", Attributes.of(type, "certificate", outcome, "failed"))).isEqualTo(1);
        }
    }
}
