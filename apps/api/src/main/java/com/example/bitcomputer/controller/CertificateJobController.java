package com.example.bitcomputer.controller;

import com.example.bitcomputer.model.CertificateJobDTO;
import com.example.bitcomputer.service.AuditService;
import com.example.bitcomputer.serviceImpl.CertificateJobService;
import jakarta.persistence.EntityNotFoundException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** 진단서 job 폴링. 본인이 시작한 job 만 보인다. */
@RestController
@RequestMapping("/api/certificate-jobs")
public class CertificateJobController {

    private final CertificateJobService certificateJobService;

    public CertificateJobController(CertificateJobService certificateJobService) {
        this.certificateJobService = certificateJobService;
    }

    @GetMapping("/{jobId}")
    public ResponseEntity<?> getJob(@PathVariable String jobId) {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("error", "인증 정보가 없습니다."));
        }
        String username = AuditService.resolveActorUsername(authentication);
        try {
            CertificateJobDTO dto = certificateJobService.getForUser(jobId, username);
            return ResponseEntity.ok(dto);
        } catch (EntityNotFoundException e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", e.getMessage()));
        }
    }
}
