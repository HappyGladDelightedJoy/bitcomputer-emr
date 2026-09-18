package com.example.bitcomputer.serviceImpl;

import com.example.bitcomputer.Repository.CertificateJobRepository;
import com.example.bitcomputer.entity.CertificateJob;
import com.example.bitcomputer.entity.CertificateJobStatus;
import com.example.bitcomputer.observability.MetricCapture;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class CertificateJobSweeperTest {

    @Test
    void marksStalePendingAndRunningAsFailed() {
        CertificateJobRepository repository = mock(CertificateJobRepository.class);
        CertificateJob stale = new CertificateJob();
        stale.setJobId("old");
        stale.setStatus(CertificateJobStatus.RUNNING);
        when(repository.findByStatusInAndCreatedAtBefore(any(), any())).thenReturn(List.of(stale));

        new CertificateJobSweeper(repository, 10).sweep();

        assertThat(stale.getStatus()).isEqualTo(CertificateJobStatus.FAILED);
        assertThat(stale.getLastError()).isEqualTo("timeout");
        assertThat(stale.getCompletedAt()).isNotNull();
        verify(repository).save(stale);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Collection<CertificateJobStatus>> statuses = ArgumentCaptor.forClass(Collection.class);
        ArgumentCaptor<LocalDateTime> before = ArgumentCaptor.forClass(LocalDateTime.class);
        verify(repository).findByStatusInAndCreatedAtBefore(statuses.capture(), before.capture());
        assertThat(statuses.getValue()).containsExactlyInAnyOrder(CertificateJobStatus.PENDING, CertificateJobStatus.RUNNING);
        assertThat(before.getValue()).isBefore(LocalDateTime.now(java.time.ZoneId.of("Asia/Seoul")).minusMinutes(9));
    }

    @Test
    void timedOutJobIsRecordedAsTimeout() {
        CertificateJobRepository repository = mock(CertificateJobRepository.class);
        CertificateJob stale = new CertificateJob();
        stale.setJobId("s-1");
        stale.setStatus(CertificateJobStatus.PENDING);
        stale.setCreatedAt(LocalDateTime.of(2026, 9, 18, 10, 0, 0));
        when(repository.findByStatusInAndCreatedAtBefore(any(), any())).thenReturn(List.of(stale));
        try (MetricCapture capture = new MetricCapture()) {
            new CertificateJobSweeper(repository, 10).sweep();
            assertThat(capture.recorded("emr.async_job.duration", Attributes.of(
                    AttributeKey.stringKey("job_type"), "certificate",
                    AttributeKey.stringKey("outcome"), "timeout",
                    AttributeKey.stringKey("phase"), "total"))).isNotEmpty();
        }
    }
}
