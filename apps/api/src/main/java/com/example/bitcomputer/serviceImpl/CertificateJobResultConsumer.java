package com.example.bitcomputer.serviceImpl;

import com.example.bitcomputer.Repository.CertificateJobRepository;
import com.example.bitcomputer.entity.CertificateJob;
import com.example.bitcomputer.entity.CertificateJobStatus;
import com.example.bitcomputer.model.CertificateAgentRequest;
import com.example.bitcomputer.observability.AuditEvents;
import com.example.bitcomputer.observability.BusinessSpan;
import com.example.bitcomputer.observability.JobMetrics;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import com.example.bitcomputer.observability.SafeDiagnostic;

/**
 * certificate.document.result 큐 소비. {@link ValidationJobResultConsumer} 와 같은 계약:
 * RUNNING → started_at, DONE → 결과, FAILED → last_error.
 *
 * <p>동기 시절의 규칙을 그대로 지킨다 - 소견이 비면 기본 템플릿 + fallback, 그리고
 * 검증기가 본 적 없는 템플릿 문장에는 verification 을 붙이지 않는다.
 *
 * <p>이미 DONE/FAILED 로 끝난 job 에는 어떤 뒤늦은 메시지(RUNNING·FAILED·DONE)도
 * 반영하지 않는다 - 메시지 순서가 뒤바뀌어 와도 먼저 확정된 결과를 덮어쓰지 않기 위함이다.
 */
@Slf4j
@ConditionalOnProperty(name = "features.ai.enabled", havingValue = "true", matchIfMissing = true)
@Service
public class CertificateJobResultConsumer {
    private static final ZoneId SEOUL_ZONE = ZoneId.of("Asia/Seoul");
    private static final String JOB_TYPE = "certificate";

    private final CertificateJobRepository repository;
    private final ObjectMapper objectMapper;

    public CertificateJobResultConsumer(CertificateJobRepository repository, ObjectMapper objectMapper) {
        this.repository = repository;
        this.objectMapper = objectMapper.copy()
                .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    }

    @Transactional
    @RabbitListener(queues = "${certificate.rabbitmq.result-queue:certificate.document.result}")
    public void consume(Map<String, Object> message) {
        // 부모 컨텍스트는 에이전트 spring-rabbit 계측이 메시지 헤더에서 꺼낸다.
        // last_error 는 워커가 보낸 문장이라 스팬 속성·로그에 넣지 않는다.
        String jobId = Objects.toString(message.get("jobId"), "");
        BusinessSpan.operation("certificate_job.result");
        BusinessSpan.job("certificate", jobId);
        Optional<CertificateJob> found = repository.findByJobIdForUpdate(jobId);
        if (found.isEmpty()) {
            log.warn("모르는 진단서 job 결과 - jobId={}", jobId);
            denyJob("JOB_NOT_FOUND", "job_not_found", jobId);
            return;
        }
        CertificateJob job = found.get();
        String status = String.valueOf(message.getOrDefault("status", ""));
        // 종료 가드보다 먼저 센다 - job 이 이미 끝난 뒤에 온 재전달 RUNNING 도 재전달로 잡는다.
        if ("RUNNING".equals(status) && Boolean.TRUE.equals(message.get("redelivered"))) {
            JobMetrics.redelivered(JOB_TYPE);
        }
        boolean terminal = job.getStatus() == CertificateJobStatus.DONE
                || job.getStatus() == CertificateJobStatus.FAILED;

        if (terminal) {
            log.info("이미 끝난 진단서 job 결과 무시 - jobId={} status={}", jobId, status);
            denyJob("JOB_ALREADY_TERMINAL", "already_terminal", jobId);
            return;
        }

        if ("RUNNING".equals(status)) {
            job.setStatus(CertificateJobStatus.RUNNING);
            if (job.getStartedAt() == null) {
                // 재전달이면 첫 시작 시각을 유지한다 - queue_wait 는 첫 시도까지의 대기다.
                job.setStartedAt(LocalDateTime.now(SEOUL_ZONE));
            }
            repository.save(job);
            BusinessSpan.jobStatus("RUNNING");
            return;
        }
        if ("FAILED".equals(status)) {
            job.setStatus(CertificateJobStatus.FAILED);
            job.setLastError(String.valueOf(message.getOrDefault("error", "certificate worker failed")));
            job.setCompletedAt(LocalDateTime.now(SEOUL_ZONE));
            repository.save(job);
            JobMetrics.completed(JOB_TYPE, "failed", job.getCreatedAt(), job.getStartedAt(), job.getCompletedAt());
            BusinessSpan.jobStatus("FAILED");
            return;
        }
        if (!"DONE".equals(status)) {
            log.warn("계약 밖 status - jobId={} status={}", jobId, status);
            denyJob("STATUS_OUT_OF_CONTRACT", "out_of_contract", jobId);
            return;
        }

        @SuppressWarnings("unchecked")
        Map<String, Object> result = (Map<String, Object>) message.get("result");
        if (result == null) {
            job.setStatus(CertificateJobStatus.FAILED);
            job.setLastError("certificate result payload is empty");
            job.setCompletedAt(LocalDateTime.now(SEOUL_ZONE));
            repository.save(job);
            JobMetrics.completed(JOB_TYPE, "failed", job.getCreatedAt(), job.getStartedAt(), job.getCompletedAt());
            BusinessSpan.jobStatus("FAILED");
            BusinessSpan.failure("RESULT_PAYLOAD_EMPTY");
            return;
        }

        Object textObj = result.get("medicalCertificate");
        String agentText = textObj instanceof String s && !s.isBlank() ? s : null;
        boolean agentTextUsed = agentText != null;
        String upstreamStatus = result.get("llmStatus") instanceof String s ? s : null;

        String medicalCertificate = agentTextUsed
                ? agentText
                : AgentDocumentServiceImpl.buildDefaultCertificateTemplate(parseRequest(job.getRequestPayloadJson()));
        String llmStatus = AgentDocumentServiceImpl.resolveCertificateLlmStatus(upstreamStatus, agentTextUsed);
        String verificationJson = agentTextUsed && result.get("verification") != null
                ? toJson(result.get("verification")) : null;

        job.setStatus(CertificateJobStatus.DONE);
        job.setMedicalCertificate(medicalCertificate);
        job.setLlmStatus(llmStatus);
        job.setVerificationJson(verificationJson);
        job.setLastError(null);
        job.setCompletedAt(LocalDateTime.now(SEOUL_ZONE));
        repository.save(job);
        JobMetrics.completed(JOB_TYPE, "done", job.getCreatedAt(), job.getStartedAt(), job.getCompletedAt());
        BusinessSpan.jobStatus("DONE");
        BusinessSpan.success();
        log.info("진단서 job 완료 - {}", SafeDiagnostic.event(SafeDiagnostic.Code.JOB_COMPLETED)
                .job(jobId).stage(SafeDiagnostic.Stage.SAVE));
    }

    /** 사람이 아닌 결과 메시지가 job 과 맞지 않는 경우. 메시지는 기존대로 버린다. */
    private static void denyJob(String reasonCode, String metricReason, String jobId) {
        AuditEvents.linkDeniedForJob("CERTIFICATE_JOB_RESULT", reasonCode, jobId);
        BusinessSpan.failure(reasonCode);
        JobMetrics.resultIgnored(JOB_TYPE, metricReason);
    }

    private CertificateAgentRequest parseRequest(String json) {
        if (json == null || json.isBlank()) return CertificateAgentRequest.builder().build();
        try {
            return objectMapper.readValue(json, CertificateAgentRequest.class);
        } catch (JsonProcessingException e) {
            // 예외 메시지에 페이로드 조각(환자 이름·소견)이 실리므로 예외 객체를 넘기지 않는다.
            log.warn("certificate job 요청 페이로드 파싱 실패, 빈 요청으로 템플릿 생성 - {}",
                    SafeDiagnostic.error(e).code(SafeDiagnostic.Code.MQ_PAYLOAD_INVALID).stage(SafeDiagnostic.Stage.PARSE));
            return CertificateAgentRequest.builder().build();
        }
    }

    private String toJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            log.warn("certificate verification 직렬화 실패, verification 없이 저장 - {}", SafeDiagnostic.error(e));
            return null;
        }
    }
}
