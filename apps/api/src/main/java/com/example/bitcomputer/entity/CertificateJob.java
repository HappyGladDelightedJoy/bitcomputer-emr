package com.example.bitcomputer.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import lombok.Data;

import java.time.LocalDateTime;
import java.time.ZoneId;

/**
 * 진단서 생성 job. 처방 검증의 {@link ValidationJob} 과 같은 모양이지만
 * history_id 가 null 일 수 있고(generate-test), 결과를 별도 테이블이 아니라
 * 이 행에 바로 담는다 - 결과가 소견 문자열 하나와 verification JSON 뿐이라
 * 테이블을 더 두면 조인만 늘어난다.
 */
@Entity
@Table(name = "certificate_job")
@Data
public class CertificateJob {
    private static final ZoneId SEOUL_ZONE = ZoneId.of("Asia/Seoul");

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "job_id", nullable = false, unique = true, length = 64)
    private String jobId;

    /** generate-test 는 진료 기록이 없으므로 null. */
    @Column(name = "history_id")
    private Integer historyId;

    /** 폴링 소유권 검사에 쓴다 - 남의 job 은 404. */
    @Column(name = "requested_by", nullable = false, length = 64)
    private String requestedBy;

    @Column(name = "certificate_type", nullable = false, length = 16)
    private String certificateType;

    @Column(name = "diagnosis_kind", length = 64)
    private String diagnosisKind;

    @Column(name = "purpose", length = 255)
    private String purpose;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 32)
    private CertificateJobStatus status = CertificateJobStatus.PENDING;

    @Column(name = "request_payload_json", columnDefinition = "TEXT")
    private String requestPayloadJson;

    @Column(name = "medical_certificate", columnDefinition = "TEXT")
    private String medicalCertificate;

    @Column(name = "llm_status", length = 20)
    private String llmStatus;

    @Column(name = "verification_json", columnDefinition = "TEXT")
    private String verificationJson;

    @Column(name = "last_error", columnDefinition = "TEXT")
    private String lastError;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;

    @Column(name = "started_at")
    private LocalDateTime startedAt;

    @Column(name = "completed_at")
    private LocalDateTime completedAt;

    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt;

    @PrePersist
    void onCreate() {
        LocalDateTime now = LocalDateTime.now(SEOUL_ZONE);
        createdAt = now;
        updatedAt = now;
    }

    @PreUpdate
    void onUpdate() {
        updatedAt = LocalDateTime.now(SEOUL_ZONE);
    }
}
