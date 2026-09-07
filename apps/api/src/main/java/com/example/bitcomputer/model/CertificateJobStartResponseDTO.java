package com.example.bitcomputer.model;

import com.example.bitcomputer.entity.CertificateJobStatus;
import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.Builder;
import lombok.Data;

@Data
@Builder
@JsonInclude(JsonInclude.Include.NON_NULL)
public class CertificateJobStartResponseDTO {
    private String jobId;
    private Integer historyId;
    private CertificateJobStatus status;
}
