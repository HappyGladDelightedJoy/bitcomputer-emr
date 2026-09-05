package com.example.bitcomputer.Repository;

import com.example.bitcomputer.entity.CertificateJob;
import com.example.bitcomputer.entity.CertificateJobStatus;
import org.springframework.data.jpa.repository.JpaRepository;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface CertificateJobRepository extends JpaRepository<CertificateJob, Long> {
    Optional<CertificateJob> findByJobId(String jobId);

    List<CertificateJob> findByStatusInAndCreatedAtBefore(
            Collection<CertificateJobStatus> statuses, LocalDateTime before);
}
