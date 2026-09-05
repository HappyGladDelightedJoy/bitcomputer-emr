package com.example.bitcomputer.model;

import com.example.bitcomputer.entity.CertificateJobStatus;
import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.Builder;
import lombok.Data;

import java.time.LocalDateTime;
import java.util.Map;

@Data
@Builder
@JsonInclude(JsonInclude.Include.NON_NULL)
public class CertificateJobDTO {
    private String jobId;
    private Integer historyId;
    private CertificateJobStatus status;
    /** DONE 일 때만. {medicalCertificate, llmStatus, verification} */
    private Map<String, Object> result;
    private String lastError;
    private LocalDateTime createdAt;
    private LocalDateTime startedAt;
    private LocalDateTime completedAt;
}
