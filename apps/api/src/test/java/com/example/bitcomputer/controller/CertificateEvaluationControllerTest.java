package com.example.bitcomputer.controller;

import com.example.bitcomputer.config.AiFeatures;
import com.example.bitcomputer.model.CertificateEvaluationRequestDTO;
import com.example.bitcomputer.model.CertificateEvaluationResultDTO;
import com.example.bitcomputer.service.CertificateEvaluationService;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class CertificateEvaluationControllerTest {

    @Test
    void disabledAiReturns503BeforeCallingEvaluationService() throws Exception {
        CertificateEvaluationService service = mock(CertificateEvaluationService.class);
        CertificateEvaluationController controller = new CertificateEvaluationController(
                service, AiFeatures.forTest(false));

        assertThatThrownBy(() -> controller.evaluate(validRequest()))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(thrown -> {
                    ResponseStatusException exception = (ResponseStatusException) thrown;
                    assertThat(exception.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
                    assertThat(exception.getReason()).contains("AI 기능", "DR 구성");
                });
        verifyNoInteractions(service);
    }

    @Test
    void enabledAiKeepsSuccessfulResponseShape() throws Exception {
        CertificateEvaluationService service = mock(CertificateEvaluationService.class);
        CertificateEvaluationResultDTO result = CertificateEvaluationResultDTO.builder()
                .score(1.0)
                .entailmentCount(1)
                .totalPairs(1)
                .premise("상병코드: J18")
                .details(List.of())
                .build();
        when(service.evaluate("충분히 긴 의학적 소견 문장입니다.", "J18", "RX1", "처방약"))
                .thenReturn(result);
        CertificateEvaluationController controller = new CertificateEvaluationController(
                service, AiFeatures.forTest(true));

        ResponseEntity<?> response = controller.evaluate(validRequest());

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).isSameAs(result);
    }

    private CertificateEvaluationRequestDTO validRequest() {
        CertificateEvaluationRequestDTO request = new CertificateEvaluationRequestDTO();
        request.setMedicalCertificate("충분히 긴 의학적 소견 문장입니다.");
        request.setDiseaseCode("J18");
        request.setPrescriptionCode("RX1");
        request.setPrescriptionName("처방약");
        return request;
    }
}
