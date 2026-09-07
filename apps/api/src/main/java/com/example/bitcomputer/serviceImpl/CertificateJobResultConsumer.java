package com.example.bitcomputer.serviceImpl;

import com.example.bitcomputer.Repository.CertificateJobRepository;
import com.example.bitcomputer.entity.CertificateJob;
import com.example.bitcomputer.entity.CertificateJobStatus;
import com.example.bitcomputer.model.CertificateAgentRequest;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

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

    private final CertificateJobRepository repository;
    private final ObjectMapper objectMapper;

    public CertificateJobResultConsumer(CertificateJobRepository repository, ObjectMapper objectMapper) {
        this.repository = repository;
        this.objectMapper = objectMapper.copy()
                .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    }

    @RabbitListener(queues = "${certificate.rabbitmq.result-queue:certificate.document.result}")
    public void consume(Map<String, Object> message) {
        String jobId = Objects.toString(message.get("jobId"), "");
        Optional<CertificateJob> found = repository.findByJobId(jobId);
        if (found.isEmpty()) {
            log.warn("모르는 진단서 job 결과 - jobId={}", jobId);
            return;
        }
        CertificateJob job = found.get();
        String status = String.valueOf(message.getOrDefault("status", ""));
        boolean terminal = job.getStatus() == CertificateJobStatus.DONE
                || job.getStatus() == CertificateJobStatus.FAILED;

        if (terminal) {
            log.info("이미 끝난 진단서 job 결과 무시 - jobId={} status={}", jobId, status);
            return;
        }

        if ("RUNNING".equals(status)) {
            job.setStatus(CertificateJobStatus.RUNNING);
            job.setStartedAt(LocalDateTime.now(SEOUL_ZONE));
            repository.save(job);
            return;
        }
        if ("FAILED".equals(status)) {
            job.setStatus(CertificateJobStatus.FAILED);
            job.setLastError(String.valueOf(message.getOrDefault("error", "certificate worker failed")));
            job.setCompletedAt(LocalDateTime.now(SEOUL_ZONE));
            repository.save(job);
            return;
        }
        if (!"DONE".equals(status)) {
            log.warn("계약 밖 status - jobId={} status={}", jobId, status);
            return;
        }

        @SuppressWarnings("unchecked")
        Map<String, Object> result = (Map<String, Object>) message.get("result");
        if (result == null) {
            job.setStatus(CertificateJobStatus.FAILED);
            job.setLastError("certificate result payload is empty");
            job.setCompletedAt(LocalDateTime.now(SEOUL_ZONE));
            repository.save(job);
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
        log.info("진단서 job 완료 - jobId={} llmStatus={}", jobId, llmStatus);
    }

    private CertificateAgentRequest parseRequest(String json) {
        if (json == null || json.isBlank()) return CertificateAgentRequest.builder().build();
        try {
            return objectMapper.readValue(json, CertificateAgentRequest.class);
        } catch (JsonProcessingException e) {
            log.warn("certificate job 요청 페이로드 파싱 실패, 빈 요청으로 템플릿 생성", e);
            return CertificateAgentRequest.builder().build();
        }
    }

    private String toJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            log.warn("certificate verification 직렬화 실패, verification 없이 저장", e);
            return null;
        }
    }
}
