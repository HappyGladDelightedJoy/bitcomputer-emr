package com.example.bitcomputer.controller;

import com.example.bitcomputer.entity.CertificateJobStatus;
import com.example.bitcomputer.jwt.JwtTokenProvider;
import com.example.bitcomputer.model.CertificateJobStartResponseDTO;
import com.example.bitcomputer.model.GenerateCertificateRequestDTO;
import com.example.bitcomputer.service.AgentDocumentService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AgentDocumentControllerGenerateTest {

    private AgentDocumentService service;
    private JwtTokenProvider jwtTokenProvider;
    private AgentDocumentController controller;

    @BeforeEach
    void setUp() {
        service = mock(AgentDocumentService.class);
        jwtTokenProvider = mock(JwtTokenProvider.class);
        when(jwtTokenProvider.generateAccessToken(any(), any())).thenReturn("access-token");
        when(jwtTokenProvider.generateRefreshToken(any())).thenReturn("refresh-token");
        controller = new AgentDocumentController(service, jwtTokenProvider);
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken("doctor1", null, List.of()));
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void generateReturns202WithJob() {
        when(service.generateCertificate(eq(42), any(), any(), any(), eq("doctor1"))).thenReturn(
                CertificateJobStartResponseDTO.builder().jobId("j-1").historyId(42)
                        .status(CertificateJobStatus.PENDING).build());
        GenerateCertificateRequestDTO req = new GenerateCertificateRequestDTO();
        req.setHistoryId(42);
        req.setCertificateType("GENERAL");

        ResponseEntity<?> res = controller.generateCertificate(req);

        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(((CertificateJobStartResponseDTO) res.getBody()).getJobId()).isEqualTo("j-1");
    }

    @Test
    void savePassesCertificateJobIdThrough() {
        ResponseEntity<?> res = controller.saveCertificate(42, null, true, "원문", "저장문", "APPROVE", "j-1");
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.OK);
        verify(service).saveCertificate(42, null, true, "원문", "저장문", "APPROVE", "j-1", "doctor1");
    }
}
