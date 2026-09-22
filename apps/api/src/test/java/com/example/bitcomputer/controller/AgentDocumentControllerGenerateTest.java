package com.example.bitcomputer.controller;

import com.example.bitcomputer.GlobalExceptionHandler;
import com.example.bitcomputer.config.AiFeatures;
import com.example.bitcomputer.entity.CertificateJobStatus;
import com.example.bitcomputer.jwt.JwtTokenProvider;
import com.example.bitcomputer.model.CertificateJobStartResponseDTO;
import com.example.bitcomputer.model.GenerateCertificateRequestDTO;
import com.example.bitcomputer.model.GenerateTestCertificateRequestDTO;
import com.example.bitcomputer.service.AgentDocumentService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class AgentDocumentControllerGenerateTest {

    private AgentDocumentService service;
    private JwtTokenProvider jwtTokenProvider;
    private AgentDocumentController controller;
    private MockMvc mockMvc;
    private ObjectMapper objectMapper;

    @BeforeEach
    void setUp() {
        service = mock(AgentDocumentService.class);
        jwtTokenProvider = mock(JwtTokenProvider.class);
        when(jwtTokenProvider.generateAccessToken(any(), any())).thenReturn("access-token");
        when(jwtTokenProvider.generateRefreshToken(any())).thenReturn("refresh-token");
        controller = new AgentDocumentController(service, jwtTokenProvider);
        objectMapper = new ObjectMapper();
        mockMvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken("doctor1", null, List.of()));
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void generateReturns202WithJob() throws Exception {
        when(service.generateCertificate(eq(42), any(), any(), any(), eq("doctor1"))).thenReturn(
                CertificateJobStartResponseDTO.builder().jobId("j-1").historyId(42)
                        .status(CertificateJobStatus.PENDING).build());

        mockMvc.perform(post("/api/agent/document/generate")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsBytes(generateRequest())))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.jobId").value("j-1"))
                .andExpect(jsonPath("$.historyId").value(42))
                .andExpect(jsonPath("$.status").value("PENDING"));
    }

    @Test
    void generateTestReturns202WithJob() throws Exception {
        when(service.generateTestCertificate(any(), any(), any(), any(), any(), any(), eq("doctor1")))
                .thenReturn(CertificateJobStartResponseDTO.builder().jobId("j-test")
                        .status(CertificateJobStatus.PENDING).build());

        mockMvc.perform(post("/api/agent/document/generate-test")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsBytes(generateTestRequest())))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.jobId").value("j-test"))
                .andExpect(jsonPath("$.historyId").doesNotExist())
                .andExpect(jsonPath("$.status").value("PENDING"));
    }

    @Test
    void generateReturns503WithPublicAiDisabledMessage() throws Exception {
        when(service.generateCertificate(any(), any(), any(), any(), any())).thenAnswer(invocation -> {
            AiFeatures.forTest(false).requireEnabled();
            return null;
        });

        mockMvc.perform(post("/api/agent/document/generate")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsBytes(generateRequest())))
                .andExpect(status().isServiceUnavailable())
                .andExpect(content().string(containsString("AI")))
                .andExpect(content().string(containsString("DR")))
                .andExpect(this::assertAiDisabledReason);
    }

    @Test
    void generateTestReturns503WithPublicAiDisabledMessage() throws Exception {
        when(service.generateTestCertificate(any(), any(), any(), any(), any(), any(), any()))
                .thenAnswer(invocation -> {
                    AiFeatures.forTest(false).requireEnabled();
                    return null;
                });

        mockMvc.perform(post("/api/agent/document/generate-test")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsBytes(generateTestRequest())))
                .andExpect(status().isServiceUnavailable())
                .andExpect(content().string(containsString("AI")))
                .andExpect(content().string(containsString("DR")))
                .andExpect(this::assertAiDisabledReason);
    }

    @Test
    void generateUnexpectedErrorReturns500WithoutExceptionReason() throws Exception {
        when(service.generateCertificate(any(), any(), any(), any(), any()))
                .thenThrow(new RuntimeException("sensitive provider detail"));

        mockMvc.perform(post("/api/agent/document/generate")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsBytes(generateRequest())))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.error").value("진단서 생성 중 오류가 발생했습니다."))
                .andExpect(content().string(not(containsString("sensitive provider detail"))));
    }

    @Test
    void generateTestUnexpectedErrorReturns500WithoutExceptionReason() throws Exception {
        when(service.generateTestCertificate(any(), any(), any(), any(), any(), any(), any()))
                .thenThrow(new RuntimeException("sensitive provider detail"));

        mockMvc.perform(post("/api/agent/document/generate-test")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsBytes(generateTestRequest())))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.error").value("진단서 테스트 생성 중 오류가 발생했습니다."))
                .andExpect(content().string(not(containsString("sensitive provider detail"))));
    }

    private GenerateCertificateRequestDTO generateRequest() {
        GenerateCertificateRequestDTO request = new GenerateCertificateRequestDTO();
        request.setHistoryId(42);
        request.setCertificateType("GENERAL");
        request.setDiagnosisKind("FINAL");
        request.setPurpose("제출용");
        return request;
    }

    private GenerateTestCertificateRequestDTO generateTestRequest() {
        GenerateTestCertificateRequestDTO request = new GenerateTestCertificateRequestDTO();
        request.setDiseaseCode("J00");
        request.setPrescriptionCode("P1");
        request.setPrescriptionName("타이레놀");
        request.setCertificateType("GENERAL");
        request.setDiagnosisKind("FINAL");
        request.setPurpose("테스트");
        return request;
    }

    private void assertAiDisabledReason(MvcResult result) {
        assertThat(result.getResolvedException()).isInstanceOf(ResponseStatusException.class);
        ResponseStatusException exception = (ResponseStatusException) result.getResolvedException();
        assertThat(exception.getReason()).contains("AI 기능", "DR 구성");
    }

    @Test
    void savePassesCertificateJobIdThrough() {
        ResponseEntity<?> res = controller.saveCertificate(42, null, true, "원문", "저장문", "APPROVE", "j-1");
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.OK);
        verify(service).saveCertificate(42, null, true, "원문", "저장문", "APPROVE", "j-1", "doctor1");
    }
}
