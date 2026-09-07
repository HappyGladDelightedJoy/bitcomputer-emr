package com.example.bitcomputer.controller;

import com.example.bitcomputer.entity.CertificateJobStatus;
import com.example.bitcomputer.model.CertificateJobDTO;
import com.example.bitcomputer.serviceImpl.CertificateJobService;
import jakarta.persistence.EntityNotFoundException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class CertificateJobControllerTest {

    private CertificateJobService service;
    private CertificateJobController controller;

    @BeforeEach
    void setUp() {
        service = mock(CertificateJobService.class);
        controller = new CertificateJobController(service);
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken("doctor1", null, List.of()));
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void returnsJobForCurrentUser() {
        when(service.getForUser("j-1", "doctor1")).thenReturn(
                CertificateJobDTO.builder().jobId("j-1").status(CertificateJobStatus.PENDING).build());

        ResponseEntity<?> res = controller.getJob("j-1");

        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(((CertificateJobDTO) res.getBody()).getJobId()).isEqualTo("j-1");
    }

    @Test
    void notFoundIs404() {
        when(service.getForUser("j-x", "doctor1")).thenThrow(new EntityNotFoundException("no"));
        assertThat(controller.getJob("j-x").getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void unauthenticatedIs401() {
        SecurityContextHolder.clearContext();
        assertThat(controller.getJob("j-1").getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }
}
