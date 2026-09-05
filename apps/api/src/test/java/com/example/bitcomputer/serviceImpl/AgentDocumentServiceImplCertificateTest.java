package com.example.bitcomputer.serviceImpl;

import com.example.bitcomputer.Repository.EmployeeRepository;
import com.example.bitcomputer.Repository.HistoryDiagnoseRepository;
import com.example.bitcomputer.Repository.HistoryDiseaseRepository;
import com.example.bitcomputer.Repository.HistoryRepository;
import com.example.bitcomputer.Repository.MedicalCertificateRepository;
import com.example.bitcomputer.Repository.PatientRepository;
import com.example.bitcomputer.config.AiFeatures;
import com.example.bitcomputer.entity.CertificateJobStatus;
import com.example.bitcomputer.entity.History;
import com.example.bitcomputer.entity.MedicalCertificateRecord;
import com.example.bitcomputer.entity.Patient;
import com.example.bitcomputer.model.CertificateAgentRequest;
import com.example.bitcomputer.model.CertificateJobStartResponseDTO;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Collections;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * generateCertificate / generateTestCertificate 가 요청을 조립해 job 을 시작하는지,
 * saveCertificate 가 llmStatus 를 job 행에서만 가져오는지 검증한다.
 * 스프링 컨텍스트 없이 생성자 주입만으로 세운다.
 */
class AgentDocumentServiceImplCertificateTest {

    private static final int HISTORY_ID = 42;

    private HistoryRepository historyRepository;
    private PatientRepository patientRepository;
    private EmployeeRepository employeeRepository;
    private HistoryDiseaseRepository historyDiseaseRepository;
    private HistoryDiagnoseRepository historyDiagnoseRepository;
    private MedicalCertificateRepository medicalCertificateRepository;
    private CertificateJobService certificateJobService;

    private AgentDocumentServiceImpl newService() {
        historyRepository = mock(HistoryRepository.class);
        patientRepository = mock(PatientRepository.class);
        employeeRepository = mock(EmployeeRepository.class);
        historyDiseaseRepository = mock(HistoryDiseaseRepository.class);
        historyDiagnoseRepository = mock(HistoryDiagnoseRepository.class);
        medicalCertificateRepository = mock(MedicalCertificateRepository.class);
        certificateJobService = mock(CertificateJobService.class);

        History history = new History();
        history.setId(HISTORY_ID);
        history.setPatientId(1);
        history.setEmployeeId(1);
        history.setDeptId(1);
        history.setEntryDate(LocalDateTime.now());
        history.setSymptomDetail("기침, 발열");

        Patient patient = new Patient();
        patient.setId(1);
        patient.setName("홍길동");
        patient.setBirth(LocalDate.of(1990, 1, 1));
        patient.setGender("M");

        when(historyRepository.findById(HISTORY_ID)).thenReturn(Optional.of(history));
        when(patientRepository.findById(1)).thenReturn(Optional.of(patient));
        when(historyDiseaseRepository.findByHistoryId(HISTORY_ID)).thenReturn(Collections.emptyList());
        when(historyDiagnoseRepository.findByHistoryId(HISTORY_ID)).thenReturn(Collections.emptyList());
        when(certificateJobService.start(any(), any())).thenAnswer(inv -> {
            CertificateAgentRequest req = inv.getArgument(0);
            return CertificateJobStartResponseDTO.builder()
                    .jobId("job-1")
                    .historyId(req.getHistoryId() > 0 ? req.getHistoryId() : null)
                    .status(CertificateJobStatus.PENDING)
                    .build();
        });

        return new AgentDocumentServiceImpl(
                historyRepository, patientRepository, employeeRepository, null,
                historyDiseaseRepository, historyDiagnoseRepository, medicalCertificateRepository,
                certificateJobService, AiFeatures.forTest(true));
    }

    @Nested
    @DisplayName("generateCertificate")
    class GenerateCertificate {

        @Test
        @DisplayName("진료 기록으로 요청을 조립해 job 을 시작하고 PENDING 을 돌려준다")
        void startsJobWithAssembledRequest() {
            AgentDocumentServiceImpl service = newService();

            CertificateJobStartResponseDTO out =
                    service.generateCertificate(HISTORY_ID, "military", "FINAL", " 제출용 ", "doctor1");

            assertThat(out.getJobId()).isEqualTo("job-1");
            assertThat(out.getStatus()).isEqualTo(CertificateJobStatus.PENDING);
            ArgumentCaptor<CertificateAgentRequest> req = ArgumentCaptor.forClass(CertificateAgentRequest.class);
            verify(certificateJobService).start(req.capture(), eq("doctor1"));
            assertThat(req.getValue().getHistoryId()).isEqualTo(HISTORY_ID);
            assertThat(req.getValue().getCertificateType()).isEqualTo("MILITARY");
            assertThat(req.getValue().getDiagnosisKind()).isEqualTo("최종 진단");
            assertThat(req.getValue().getPurpose()).isEqualTo("제출용");
            assertThat(req.getValue().getPatientName()).isEqualTo("홍길동");
        }

        @Test
        @DisplayName("AI 가 꺼져 있으면 job 을 시작하지 않는다")
        void aiDisabledDoesNotStart() {
            newService();
            AgentDocumentServiceImpl service = new AgentDocumentServiceImpl(
                    historyRepository, patientRepository, employeeRepository, null,
                    historyDiseaseRepository, historyDiagnoseRepository, medicalCertificateRepository,
                    certificateJobService, AiFeatures.forTest(false));

            assertThatThrownBy(() -> service.generateCertificate(HISTORY_ID, "GENERAL", "FINAL", "", "doctor1"))
                    .isInstanceOf(RuntimeException.class);
            verify(certificateJobService, org.mockito.Mockito.never()).start(any(), any());
        }
    }

    @Nested
    @DisplayName("generateTestCertificate")
    class GenerateTestCertificate {

        @Test
        @DisplayName("historyId 0 으로 요청을 조립한다")
        void startsJobWithHistoryZero() {
            AgentDocumentServiceImpl service = newService();

            CertificateJobStartResponseDTO out = service.generateTestCertificate(
                    "J00", "P1", "타이레놀", "GENERAL", "CLINICAL_ESTIMATE", "", "doctor1");

            assertThat(out.getHistoryId()).isNull();
            ArgumentCaptor<CertificateAgentRequest> req = ArgumentCaptor.forClass(CertificateAgentRequest.class);
            verify(certificateJobService).start(req.capture(), eq("doctor1"));
            assertThat(req.getValue().getHistoryId()).isEqualTo(0);
            assertThat(req.getValue().getDiagnosisKind()).isEqualTo("임상적 추정");
            assertThat(req.getValue().getDiagnoses()).hasSize(1);
        }

        @Test
        @DisplayName("필수 입력이 비면 IllegalArgumentException")
        void blankInputRejected() {
            AgentDocumentServiceImpl service = newService();
            assertThatThrownBy(() -> service.generateTestCertificate(
                    " ", "P1", "타이레놀", "GENERAL", "FINAL", "", "doctor1"))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Nested
    @DisplayName("saveCertificate")
    class SaveCertificate {

        @Test
        @DisplayName("agentUsed 이고 job 이 DONE 이면 job 의 llmStatus 를 저장한다")
        void savesLlmStatusFromJob() {
            AgentDocumentServiceImpl service = newService();
            when(certificateJobService.findLlmStatus(eq("job-1"), eq("doctor1"))).thenReturn(Optional.of("stub"));

            service.saveCertificate(HISTORY_ID, null, true, "원문", "저장문", "APPROVE", "job-1", "doctor1");

            ArgumentCaptor<MedicalCertificateRecord> rec = ArgumentCaptor.forClass(MedicalCertificateRecord.class);
            verify(medicalCertificateRepository).save(rec.capture());
            assertThat(rec.getValue().getLlmStatus()).isEqualTo("stub");
            assertThat(rec.getValue().isAgentUsed()).isTrue();
        }

        @Test
        @DisplayName("agentUsed 인데 job 이 없거나 DONE 이 아니면 fallback 으로 저장한다")
        void missingJobFallsBack() {
            AgentDocumentServiceImpl service = newService();
            when(certificateJobService.findLlmStatus(any(), any())).thenReturn(Optional.empty());

            service.saveCertificate(HISTORY_ID, null, true, "원문", "저장문", "APPROVE", "job-x", "doctor1");

            ArgumentCaptor<MedicalCertificateRecord> rec = ArgumentCaptor.forClass(MedicalCertificateRecord.class);
            verify(medicalCertificateRepository).save(rec.capture());
            assertThat(rec.getValue().getLlmStatus()).isEqualTo("fallback");
        }

        @Test
        @DisplayName("agentUsed 가 아니면 llmStatus 는 null 이고 job 을 조회하지 않는다")
        void notAgentUsedStoresNull() {
            AgentDocumentServiceImpl service = newService();

            service.saveCertificate(HISTORY_ID, null, false, "", "저장문", "NONE", "job-1", "doctor1");

            ArgumentCaptor<MedicalCertificateRecord> rec = ArgumentCaptor.forClass(MedicalCertificateRecord.class);
            verify(medicalCertificateRepository).save(rec.capture());
            assertThat(rec.getValue().getLlmStatus()).isNull();
            verify(certificateJobService, org.mockito.Mockito.never()).findLlmStatus(any(), any());
        }
    }

    @Test
    @DisplayName("기본 템플릿은 처방명을 포함한다 (컨슈머가 빈 소견에 쓴다)")
    void defaultTemplateMentionsPrescriptions() {
        CertificateAgentRequest req = CertificateAgentRequest.builder()
                .diagnosisKind("최종 진단")
                .symptomDetail("기침")
                .diagnoses(java.util.List.of(CertificateAgentRequest.DiagnoseInfo.builder()
                        .code("P1").name("타이레놀").dose(1).time(1).days(1).build()))
                .build();
        String text = AgentDocumentServiceImpl.buildDefaultCertificateTemplate(req);
        assertThat(text).contains("타이레놀").contains("보존적 치료와 증상 조절을 위한 약물치료를 시행하였습니다.");
    }
}
