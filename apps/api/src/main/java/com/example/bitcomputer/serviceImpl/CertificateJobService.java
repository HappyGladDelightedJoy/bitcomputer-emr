package com.example.bitcomputer.serviceImpl;

import com.example.bitcomputer.observability.SafeDiagnostic;

import com.example.bitcomputer.Repository.CertificateJobRepository;
import com.example.bitcomputer.entity.CertificateJob;
import com.example.bitcomputer.entity.CertificateJobStatus;
import com.example.bitcomputer.model.CertificateAgentRequest;
import com.example.bitcomputer.model.CertificateJobDTO;
import com.example.bitcomputer.model.CertificateJobStartResponseDTO;
import com.example.bitcomputer.observability.AuditEvents;
import com.example.bitcomputer.observability.BusinessSpan;
import com.example.bitcomputer.observability.JobMetrics;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.EntityNotFoundException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * 진단서 생성 job 의 시작·조회. 결과 갱신은 별도 컨슈머가 담당한다.
 *
 * <p>큐에 싣는 페이로드의 {@code request} 는 {@link CertificateAgentRequest} 를
 * snake_case 로 직렬화한 맵이다 - certificate-api 의 요청 모델과 1:1 이라
 * 워커가 그대로 파이썬 모델에 넣는다.
 */
@Slf4j
@Service
public class CertificateJobService {

    private final CertificateJobRepository repository;
    private final RabbitTemplate rabbitTemplate;
    private final ObjectMapper objectMapper;
    private final String requestQueue;

    public CertificateJobService(
            CertificateJobRepository repository,
            RabbitTemplate rabbitTemplate,
            ObjectMapper objectMapper,
            @Value("${certificate.rabbitmq.request-queue:certificate.document.request}") String requestQueue) {
        this.repository = repository;
        this.rabbitTemplate = rabbitTemplate;
        this.objectMapper = objectMapper;
        this.requestQueue = requestQueue;
    }

    public CertificateJobStartResponseDTO start(CertificateAgentRequest request, String username) {
        String jobId = UUID.randomUUID().toString();
        BusinessSpan.operation("certificate_job.start");
        BusinessSpan.job("certificate", jobId);
        // generate-test 는 historyId 0 으로 온다. 진료 기록이 아니므로 null 로 남긴다.
        Integer historyId = request.getHistoryId() != null && request.getHistoryId() > 0
                ? request.getHistoryId() : null;
        Map<String, Object> requestMap = objectMapper.convertValue(request, new TypeReference<>() {});

        CertificateJob job = new CertificateJob();
        job.setJobId(jobId);
        job.setHistoryId(historyId);
        job.setRequestedBy(username);
        job.setCertificateType(request.getCertificateType());
        job.setDiagnosisKind(request.getDiagnosisKind());
        job.setPurpose(request.getPurpose());
        job.setStatus(CertificateJobStatus.PENDING);
        job.setRequestPayloadJson(toJson(requestMap));
        repository.save(job);

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("jobId", jobId);
        payload.put("historyId", historyId);
        payload.put("request", requestMap);
        // 발행 스팬과 traceparent 헤더는 에이전트(rabbitmq-2.7 ChannelPublishAdvice)가 만든다.
        try {
            rabbitTemplate.convertAndSend(requestQueue, payload);
        } catch (RuntimeException e) {
            JobMetrics.publish("certificate", "failed");
            throw e;
        }
        JobMetrics.publish("certificate", "ok");
        BusinessSpan.jobStatus("PENDING");
        BusinessSpan.success();
        log.info("진단서 job 발행 - {}", SafeDiagnostic.event(SafeDiagnostic.Code.JOB_STARTED)
                .job(jobId).dependency(SafeDiagnostic.Dependency.MQ).stage(SafeDiagnostic.Stage.PUBLISH));

        return CertificateJobStartResponseDTO.builder()
                .jobId(jobId)
                .historyId(historyId)
                .status(CertificateJobStatus.PENDING)
                .build();
    }

    /**
     * 남의 job 은 존재 자체를 숨긴다 - 404. 없음과 남의 것은 응답 메시지를 같게 두고
     * 감사 이벤트의 reason_code 로만 가른다. 폴링마다 GRANTED 이벤트는 남기지 않는다.
     */
    public CertificateJobDTO getForUser(String jobId, String username) {
        BusinessSpan.operation("certificate_job.poll");
        Optional<CertificateJob> found = repository.findByJobId(jobId);
        if (found.isEmpty()) {
            denyLink("CERTIFICATE_JOB_VIEW", "JOB_NOT_FOUND");
            throw new EntityNotFoundException("CertificateJob not found: " + jobId);
        }
        CertificateJob job = found.get();
        if (job.getRequestedBy() == null || !job.getRequestedBy().equals(username)) {
            denyLink("CERTIFICATE_JOB_VIEW", "JOB_OWNER_MISMATCH");
            throw new EntityNotFoundException("CertificateJob not found: " + jobId);
        }
        BusinessSpan.job("certificate", job.getJobId());
        BusinessSpan.jobStatus(job.getStatus().name());
        BusinessSpan.success();
        Map<String, Object> result = null;
        if (job.getStatus() == CertificateJobStatus.DONE) {
            result = new LinkedHashMap<>();
            result.put("medicalCertificate", job.getMedicalCertificate());
            result.put("llmStatus", job.getLlmStatus());
            result.put("verification", parseMap(job.getVerificationJson()));
        }
        return CertificateJobDTO.builder()
                .jobId(job.getJobId())
                .historyId(job.getHistoryId())
                .status(job.getStatus())
                .result(result)
                .lastError(job.getLastError())
                .createdAt(job.getCreatedAt())
                .startedAt(job.getStartedAt())
                .completedAt(job.getCompletedAt())
                .build();
    }

    /** 저장 시 llm_status 의 유일한 출처. 본인 job 의 DONE 행만 대상이다. */
    public Optional<String> findLlmStatus(String jobId, String username) {
        // 여기서 거부돼도 저장은 fallback 으로 계속되므로 스팬 결과는 바꾸지 않고 이벤트만 남긴다.
        if (jobId == null || jobId.isBlank()) {
            AuditEvents.linkDenied("CERTIFICATE_SAVE_JOB_LINK", "JOB_ID_MISSING");
            return Optional.empty();
        }
        Optional<CertificateJob> found = repository.findByJobId(jobId);
        if (found.isEmpty()) {
            AuditEvents.linkDenied("CERTIFICATE_SAVE_JOB_LINK", "JOB_NOT_FOUND");
            return Optional.empty();
        }
        CertificateJob job = found.get();
        // 소유자를 상태보다 먼저 본다 - 남의 job 의 진행 상태를 코드로 흘리지 않는다.
        if (job.getRequestedBy() == null || !job.getRequestedBy().equals(username)) {
            AuditEvents.linkDenied("CERTIFICATE_SAVE_JOB_LINK", "JOB_OWNER_MISMATCH");
            return Optional.empty();
        }
        if (job.getStatus() != CertificateJobStatus.DONE) {
            AuditEvents.linkDenied("CERTIFICATE_SAVE_JOB_LINK", "JOB_NOT_DONE");
            return Optional.empty();
        }
        return Optional.ofNullable(job.getLlmStatus()).filter(s -> !s.isBlank());
    }

    private static void denyLink(String action, String reasonCode) {
        AuditEvents.linkDenied(action, reasonCode);
        BusinessSpan.failure(reasonCode);
    }

    private Map<String, Object> parseMap(String json) {
        if (json == null || json.isBlank()) return null;
        try {
            return objectMapper.readValue(json, new TypeReference<>() {});
        } catch (JsonProcessingException e) {
            return Map.of("raw", json);
        }
    }

    private String toJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("certificate job 직렬화 실패", e);
        }
    }
}
