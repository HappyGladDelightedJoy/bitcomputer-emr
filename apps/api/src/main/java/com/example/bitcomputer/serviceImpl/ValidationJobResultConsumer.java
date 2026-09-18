package com.example.bitcomputer.serviceImpl;

import com.example.bitcomputer.observability.SafeDiagnostic;

import com.example.bitcomputer.Repository.ValidationJobRepository;
import com.example.bitcomputer.Repository.ValidationResultRepository;
import com.example.bitcomputer.entity.ValidationJob;
import com.example.bitcomputer.entity.ValidationJobStatus;
import com.example.bitcomputer.entity.ValidationResult;
import com.example.bitcomputer.observability.AuditEvents;
import com.example.bitcomputer.observability.BusinessSpan;
import com.example.bitcomputer.observability.JobMetrics;
import com.fasterxml.jackson.core.JsonProcessingException;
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

@Slf4j
/**
 * AI 가 켜져 있을 때만 구성한다. 이 소비자가 살아 있으면 {@code @RabbitListener}
 * 가 브로커에 연결을 시도하는데, DR 구성에는 RabbitMQ 가 없다.
 *
 * <p>이미 DONE/FAILED 로 끝난 job 에는 뒤늦은 메시지를 반영하지 않는다(진단서 소비자와 같은 규칙).
 * 모르는 jobId 는 예외를 던지지 않고 버린다 - 던지면 기본 컨테이너 설정에서 무한 requeue 된다.
 */
@ConditionalOnProperty(name = "features.ai.enabled", havingValue = "true", matchIfMissing = true)
@Service
public class ValidationJobResultConsumer {
    private static final ZoneId SEOUL_ZONE = ZoneId.of("Asia/Seoul");
    private static final String JOB_TYPE = "validation";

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

    @Transactional
    @RabbitListener(queues = "${validation.rabbitmq.result-queue:validation.prescription.result}")
    public void consume(Map<String, Object> message) {
        // 부모 컨텍스트는 에이전트 spring-rabbit 계측이 메시지 헤더에서 꺼낸다. 워커가 헤더를
        // 넣지 않으면(구 이미지) 이 소비 스팬은 새 트레이스로 시작한다.
        // last_error 는 워커가 보낸 문장이라 스팬 속성·로그에 넣지 않는다.
        String jobId = Objects.toString(message.get("jobId"), "");
        BusinessSpan.operation("validation_job.result");
        BusinessSpan.job(JOB_TYPE, jobId);
        Optional<ValidationJob> found = validationJobRepository.findByJobIdForUpdate(jobId);
        if (found.isEmpty()) {
            log.warn("모르는 검증 job 결과 - jobId={}", jobId);
            ignore("JOB_NOT_FOUND", "job_not_found", jobId);
            return;
        }
        ValidationJob job = found.get();
        String status = String.valueOf(message.getOrDefault("status", ""));
        // 종료 가드보다 먼저 센다 - job 이 이미 끝난 뒤에 온 재전달 RUNNING 도 재전달로 잡는다.
        if ("RUNNING".equals(status) && Boolean.TRUE.equals(message.get("redelivered"))) {
            JobMetrics.redelivered(JOB_TYPE);
        }
        if (job.getStatus() == ValidationJobStatus.DONE || job.getStatus() == ValidationJobStatus.FAILED) {
            log.info("이미 끝난 검증 job 결과 무시 - jobId={} status={}", jobId, status);
            ignore("JOB_ALREADY_TERMINAL", "already_terminal", jobId);
            return;
        }
        if ("RUNNING".equals(status)) {
            job.setStatus(ValidationJobStatus.RUNNING);
            if (job.getStartedAt() == null) {
                // 재전달이면 첫 시작 시각을 유지한다 - queue_wait 는 첫 시도까지의 대기다.
                job.setStartedAt(LocalDateTime.now(SEOUL_ZONE));
            }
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
            finished(job, "failed");
            return;
        }
        if (!"DONE".equals(status)) {
            log.warn("계약 밖 status - jobId={} status={}", jobId, status);
            ignore("STATUS_OUT_OF_CONTRACT", "out_of_contract", jobId);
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
            finished(job, "failed");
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
        finished(job, "done");
        log.info("검증 job 결과 저장 완료 - {}", SafeDiagnostic.event(SafeDiagnostic.Code.JOB_COMPLETED)
                .job(jobId).stage(SafeDiagnostic.Stage.SAVE));
    }

    /** 사람이 아닌 결과 메시지가 job 과 맞지 않는 경우. 메시지는 버린다(requeue 없음). */
    private static void ignore(String reasonCode, String metricReason, String jobId) {
        AuditEvents.linkDeniedForJob("VALIDATION_JOB_RESULT", reasonCode, jobId);
        BusinessSpan.failure(reasonCode);
        JobMetrics.resultIgnored(JOB_TYPE, metricReason);
    }

    private static void finished(ValidationJob job, String outcome) {
        JobMetrics.completed(JOB_TYPE, outcome, job.getCreatedAt(), job.getStartedAt(), job.getCompletedAt());
    }

    private String toJson(Map<String, Object> value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("validation result 직렬화 실패", e);
        }
    }
}
