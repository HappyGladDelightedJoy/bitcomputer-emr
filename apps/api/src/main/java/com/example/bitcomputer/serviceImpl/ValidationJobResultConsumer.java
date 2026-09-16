package com.example.bitcomputer.serviceImpl;

import com.example.bitcomputer.observability.SafeDiagnostic;

import com.example.bitcomputer.Repository.ValidationJobRepository;
import com.example.bitcomputer.Repository.ValidationResultRepository;
import com.example.bitcomputer.entity.ValidationJob;
import com.example.bitcomputer.entity.ValidationJobStatus;
import com.example.bitcomputer.entity.ValidationResult;
import com.example.bitcomputer.observability.AuditEvents;
import com.example.bitcomputer.observability.BusinessSpan;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Map;
import java.util.Optional;

@Slf4j
/**
 * AI 가 켜져 있을 때만 구성한다. 이 소비자가 살아 있으면 {@code @RabbitListener}
 * 가 브로커에 연결을 시도하는데, DR 구성에는 RabbitMQ 가 없다.
 */
@ConditionalOnProperty(name = "features.ai.enabled", havingValue = "true", matchIfMissing = true)
@Service
public class ValidationJobResultConsumer {
    private static final ZoneId SEOUL_ZONE = ZoneId.of("Asia/Seoul");

    private final ValidationJobRepository validationJobRepository;
    private final ValidationResultRepository validationResultRepository;
    private final ObjectMapper objectMapper;

    public ValidationJobResultConsumer(
            ValidationJobRepository validationJobRepository,
            ValidationResultRepository validationResultRepository,
            ObjectMapper objectMapper) {
        this.validationJobRepository = validationJobRepository;
        this.validationResultRepository = validationResultRepository;
        this.objectMapper = objectMapper;
    }

    @RabbitListener(queues = "${validation.rabbitmq.result-queue:validation.prescription.result}")
    public void consume(Map<String, Object> message) {
        // 부모 컨텍스트는 에이전트 spring-rabbit 계측이 메시지 헤더에서 꺼낸다. 워커가 헤더를
        // 넣지 않으면(구 이미지) 이 소비 스팬은 새 트레이스로 시작한다.
        // last_error 는 워커가 보낸 문장이라 스팬 속성·로그에 넣지 않는다.
        String jobId = String.valueOf(message.get("jobId"));
        BusinessSpan.operation("validation_job.result");
        BusinessSpan.job("validation", jobId);
        Optional<ValidationJob> found = validationJobRepository.findByJobId(jobId);
        if (found.isEmpty()) {
            AuditEvents.linkDeniedForJob("VALIDATION_JOB_RESULT", "JOB_NOT_FOUND", jobId);
            BusinessSpan.failure("JOB_NOT_FOUND");
            throw new IllegalStateException("ValidationJob not found: " + jobId);
        }
        ValidationJob job = found.get();
        String status = String.valueOf(message.getOrDefault("status", ""));
        if ("RUNNING".equals(status)) {
            job.setStatus(ValidationJobStatus.RUNNING);
            job.setStartedAt(LocalDateTime.now(SEOUL_ZONE));
            validationJobRepository.save(job);
            BusinessSpan.jobStatus("RUNNING");
            return;
        }
        if ("FAILED".equals(status)) {
            job.setStatus(ValidationJobStatus.FAILED);
            job.setLastError(String.valueOf(message.getOrDefault("error", "validation agent failed")));
            job.setCompletedAt(LocalDateTime.now(SEOUL_ZONE));
            validationJobRepository.save(job);
            BusinessSpan.jobStatus("FAILED");
            return;
        }

        @SuppressWarnings("unchecked")
        Map<String, Object> result = (Map<String, Object>) message.get("result");
        if (result == null) {
            job.setStatus(ValidationJobStatus.FAILED);
            job.setLastError("validation result payload is empty");
            job.setCompletedAt(LocalDateTime.now(SEOUL_ZONE));
            validationJobRepository.save(job);
            BusinessSpan.jobStatus("FAILED");
            BusinessSpan.failure("RESULT_PAYLOAD_EMPTY");
            return;
        }

        ValidationResult validationResult = new ValidationResult();
        validationResult.setEventId(0L);
        validationResult.setHistoryId(job.getHistoryId());
        validationResult.setOverallStatus(String.valueOf(result.getOrDefault("overallStatus", "NEEDS_REVIEW")));
        validationResult.setSummary(String.valueOf(result.getOrDefault("summary", "")));
        validationResult.setResultJson(toJson(result));
        validationResult.setShouldNotifyDoctor(Boolean.TRUE.equals(result.get("shouldNotifyDoctor")));
        validationResult.setShouldBlockAutoPrescription(Boolean.TRUE.equals(result.get("shouldBlockAutoPrescription")));
        ValidationResult saved = validationResultRepository.save(validationResult);

        job.setStatus(ValidationJobStatus.DONE);
        job.setResultId(saved.getId());
        job.setLastError(null);
        job.setCompletedAt(LocalDateTime.now(SEOUL_ZONE));
        validationJobRepository.save(job);
        BusinessSpan.jobStatus("DONE");
        BusinessSpan.success();
        log.info("검증 job 결과 저장 완료 - {}", SafeDiagnostic.event(SafeDiagnostic.Code.JOB_COMPLETED)
                .job(jobId).stage(SafeDiagnostic.Stage.SAVE));
    }

    private String toJson(Map<String, Object> value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("validation result 직렬화 실패", e);
        }
    }
}
