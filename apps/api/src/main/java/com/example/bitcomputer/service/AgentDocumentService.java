package com.example.bitcomputer.service;

import com.example.bitcomputer.model.CertificateFormDTO;
import com.example.bitcomputer.model.CertificateHistoryDTO;
import com.example.bitcomputer.model.CertificateJobStartResponseDTO;
import com.example.bitcomputer.model.PastPrescriptionDTO;
import org.springframework.web.multipart.MultipartFile;

import java.util.List;

public interface AgentDocumentService {

    /**
     * 진단서 목록 조회 - 환자명/날짜 범위로 진료 기록 검색
     */
    List<CertificateHistoryDTO> searchCertificates(
            String patientName,
            String patientNumber,
            String department,
            String doctorName,
            String startDate,
            String endDate
    );

    /**
     * 진단서 작성 폼용 환자 상세 조회
     */
    CertificateFormDTO getHistoryDetail(Integer historyId);

    /**
     * 해당 환자의 과거 처방 목록 조회 (현재 historyId 제외)
     */
    List<PastPrescriptionDTO> getPastPrescriptions(Integer historyId);

    /**
     * AI 에이전트 진단서 생성 job 시작. 결과는 GET /api/certificate-jobs/{jobId} 로 폴링한다.
     */
    CertificateJobStartResponseDTO generateCertificate(
            Integer historyId,
            String certificateType,
            String diagnosisKind,
            String purpose,
            String username
    );

    /**
     * 프론트 성능검사용(엑셀 행 기반) 진단서 생성 job 시작
     */
    CertificateJobStartResponseDTO generateTestCertificate(
            String diseaseCode,
            String prescriptionCode,
            String prescriptionName,
            String certificateType,
            String diagnosisKind,
            String purpose,
            String username
    );

    /**
     * 진단서 저장 (PDF 파일 + 메타데이터). certificateJobId 가 DONE 인 job 이면
     * 그 llmStatus 를 함께 남긴다.
     */
    void saveCertificate(
            Integer historyId,
            MultipartFile pdfFile,
            boolean agentUsed,
            String originalMedicalCertificate,
            String savedMedicalCertificate,
            String feedbackType,
            String certificateJobId,
            String username
    );
}
