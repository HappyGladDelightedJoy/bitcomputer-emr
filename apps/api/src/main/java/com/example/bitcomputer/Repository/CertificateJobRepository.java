package com.example.bitcomputer.Repository;

import com.example.bitcomputer.entity.CertificateJob;
import com.example.bitcomputer.entity.CertificateJobStatus;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface CertificateJobRepository extends JpaRepository<CertificateJob, Long> {
    Optional<CertificateJob> findByJobId(String jobId);

    /**
     * 같은 jobId 결과 메시지가 여러 replica 에서 동시에 소비될 수 있다. 행 잠금 없이 각자
     * PENDING 을 읽으면, 나중에 커밋하는 쪽이 먼저 끝난 종료 상태(DONE/FAILED)를 덮어쓴다.
     * 결과 소비자는 이 조회로 행을 잠근 뒤에만 상태를 바꾼다.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select j from CertificateJob j where j.jobId = :jobId")
    Optional<CertificateJob> findByJobIdForUpdate(@Param("jobId") String jobId);

    List<CertificateJob> findByStatusInAndCreatedAtBefore(
            Collection<CertificateJobStatus> statuses, LocalDateTime before);
}
