package com.example.bitcomputer.serviceImpl;

import com.example.bitcomputer.observability.SafeDiagnostic;

import com.example.bitcomputer.Repository.CertificateJobRepository;
import com.example.bitcomputer.entity.CertificateJob;
import com.example.bitcomputer.entity.CertificateJobStatus;
import com.example.bitcomputer.observability.BusinessSpan;
import com.example.bitcomputer.observability.JobMetrics;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;

/**
 * 워커가 죽었거나 브로커가 메시지를 잃어 영원히 PENDING/RUNNING 인 job 을 FAILED 로.
 * 프론트 폴링 상한(180초)보다 넉넉히 뒤(기본 10분)에만 건드린다.
 * {@code @EnableScheduling} 은 BitComputerApplication 에 이미 있다.
 */
@Slf4j
@ConditionalOnProperty(name = "features.ai.enabled", havingValue = "true", matchIfMissing = true)
@Component
public class CertificateJobSweeper {
    private static final ZoneId SEOUL_ZONE = ZoneId.of("Asia/Seoul");

    private final CertificateJobRepository repository;
    private final long staleMinutes;

    public CertificateJobSweeper(
            CertificateJobRepository repository,
            @Value("${certificate.job.stale-minutes:10}") long staleMinutes) {
        this.repository = repository;
        this.staleMinutes = staleMinutes;
    }

    @Scheduled(fixedDelayString = "${certificate.job.sweep-delay-ms:60000}", initialDelayString = "60000")
    public void sweep() {
        BusinessSpan.operation("certificate_job.sweep");
        LocalDateTime before = LocalDateTime.now(SEOUL_ZONE).minusMinutes(staleMinutes);
        List<CertificateJob> stale = repository.findByStatusInAndCreatedAtBefore(
                List.of(CertificateJobStatus.PENDING, CertificateJobStatus.RUNNING), before);
        BusinessSpan.itemCount(stale.size());
        for (CertificateJob job : stale) {
            job.setStatus(CertificateJobStatus.FAILED);
            job.setLastError("timeout");
            job.setCompletedAt(LocalDateTime.now(SEOUL_ZONE));
            repository.save(job);
            JobMetrics.completed("certificate", "timeout", job.getCreatedAt(), job.getStartedAt(), job.getCompletedAt());
            log.warn("진단서 job 타임아웃 처리 - {}", SafeDiagnostic.event(SafeDiagnostic.Code.JOB_TIMEOUT)
                    .job(job.getJobId()).stage(SafeDiagnostic.Stage.RUN));
        }
    }
}
