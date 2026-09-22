package com.example.bitcomputer.controller;

import com.example.bitcomputer.GlobalExceptionHandler;
import com.example.bitcomputer.config.AiFeatures;
import com.example.bitcomputer.model.RadiologyAnalysisResponseDTO;
import com.example.bitcomputer.service.RadiologyReportService;
import com.example.bitcomputer.util.ImageStorageUtil;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class RadiologyReportControllerTest {

    private RadiologyReportService service;
    private MockMvc mockMvc;
    private ObjectMapper objectMapper;

    @BeforeEach
    void setUp() {
        service = mock(RadiologyReportService.class);
        RadiologyReportController controller = new RadiologyReportController(
                service,
                mock(ImageStorageUtil.class),
                AiFeatures.forTest(true));
        mockMvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
        objectMapper = new ObjectMapper();
    }

    @Test
    void reportPreservesDisabledAi503() throws Exception {
        RadiologyReportController controller = new RadiologyReportController(
                service,
                mock(ImageStorageUtil.class),
                AiFeatures.forTest(false));
        MockMvc disabledMockMvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();

        disabledMockMvc.perform(post("/api/radiology/report")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsBytes(requestBody())))
                .andExpect(status().isServiceUnavailable())
                .andExpect(content().string(containsString("AI")))
                .andExpect(content().string(containsString("DR")))
                .andExpect(this::assertAiDisabledReason);
        verifyNoInteractions(service);
    }

    @Test
    void reportKeepsSuccessfulResponseShape() throws Exception {
        RadiologyAnalysisResponseDTO response = new RadiologyAnalysisResponseDTO(
                "/images/heatmap.png",
                List.of(new RadiologyAnalysisResponseDTO.PredictedDisease("Pneumonia", 0.9, "finding")),
                null,
                "real",
                null,
                "cv");
        when(service.processRadiologyReport(any())).thenReturn(response);

        mockMvc.perform(post("/api/radiology/report")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsBytes(requestBody())))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(content().string(containsString("/images/heatmap.png")));
    }

    @Test
    void reportKeepsUnexpectedErrorsAsEmpty500() throws Exception {
        when(service.processRadiologyReport(any())).thenThrow(new RuntimeException("provider detail"));

        mockMvc.perform(post("/api/radiology/report")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsBytes(requestBody())))
                .andExpect(status().isInternalServerError())
                .andExpect(content().string(""));
    }

    @Test
    void reportKeepsUpstream500ReasonOutOfResponse() throws Exception {
        when(service.processRadiologyReport(any())).thenThrow(
                new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "sensitive upstream detail"));

        mockMvc.perform(post("/api/radiology/report")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsBytes(requestBody())))
                .andExpect(status().isInternalServerError())
                .andExpect(content().string(""));
    }

    @Test
    void reportSanitizesServiceOriginated503() throws Exception {
        when(service.processRadiologyReport(any())).thenThrow(
                new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "sensitive upstream detail"));

        mockMvc.perform(post("/api/radiology/report")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsBytes(requestBody())))
                .andExpect(status().isInternalServerError())
                .andExpect(content().string(""));
    }

    private Object requestBody() {
        return java.util.Map.of(
                "radiologyRequestId", 7,
                "patientId", 11,
                "employeeId", 3,
                "deptId", 2,
                "detailImageAddress", "images/7/original/xray.png",
                "view", "PA");
    }

    private void assertAiDisabledReason(MvcResult result) {
        assertThat(result.getResolvedException()).isInstanceOf(ResponseStatusException.class);
        ResponseStatusException exception = (ResponseStatusException) result.getResolvedException();
        assertThat(exception.getReason()).contains("AI 기능", "DR 구성");
    }
}
