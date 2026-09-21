package com.example.bitcomputer.serviceImpl;

import ch.qos.logback.classic.spi.ILoggingEvent;
import com.example.bitcomputer.Repository.CertificateJobRepository;
import com.example.bitcomputer.Repository.DiagnoseRepository;
import com.example.bitcomputer.Repository.DiseaseRepository;
import com.example.bitcomputer.Repository.HistoryDiagnoseRepository;
import com.example.bitcomputer.Repository.HistoryDiseaseRepository;
import com.example.bitcomputer.Repository.HistoryRepository;
import com.example.bitcomputer.Repository.ValidationJobRepository;
import com.example.bitcomputer.Repository.ValidationResultRepository;
import com.example.bitcomputer.cache.HistoryDiagnoseCache;
import com.example.bitcomputer.cache.HistoryDiseaseCache;
import com.example.bitcomputer.cache.PatientHistoryCache;
import com.example.bitcomputer.entity.CertificateJob;
import com.example.bitcomputer.entity.CertificateJobStatus;
import com.example.bitcomputer.entity.History;
import com.example.bitcomputer.observability.AuditEventCapture;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.EntityNotFoundException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.security.access.AccessDeniedException;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static com.example.bitcomputer.observability.AuditEventCapture.kv;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 링크 검증(진료 기록 소유자, job 소유자·상태) 거부가 기존 예외·반환값을 바꾸지 않고
 * link_validation 이벤트를 남기는지 본다.
 */
class LinkValidationAuditTest {

    private AuditEventCapture capture;

    @BeforeEach
    void openCapture() {
        capture = new AuditEventCapture();
    }

    @AfterEach
    void closeCapture() {
        capture.close();
    }

    private static History history(int id, int employeeId) {
        History history = new History();
        history.setId(id);
        history.setEmployeeId(employeeId);
        return history;
    }

    private ILoggingEvent onlyEvent(String action) {
        List<ILoggingEvent> events = capture.byAction(action);
        assertThat(events).hasSize(1);
        return events.get(0);
    }

    private static void assertLinkDenied(ILoggingEvent event, String reasonCode) {
        assertThat(kv(event, "event_type")).isEqualTo("link_validation");
        assertThat(kv(event, "outcome")).isEqualTo("DENIED");
        assertThat(kv(event, "reason_code")).isEqualTo(reasonCode);
    }

    @Test
    void diagnosesSetByAnotherEmployeeIsDeniedAndStillForbidden() {
        HistoryRepository historyRepository = mock(HistoryRepository.class);
        when(historyRepository.findById(11)).thenReturn(Optional.of(history(11, 7)));
        HistoryDiagnoseServiceImpl service = new HistoryDiagnoseServiceImpl(
                mock(HistoryDiagnoseRepository.class), historyRepository, mock(DiagnoseRepository.class),
                mock(HistoryDiagnoseCache.class), mock(PatientHistoryCache.class));

        assertThatThrownBy(() -> service.setDiagnosesForHistory(8, 11, List.of()))
                .isInstanceOf(AccessDeniedException.class)
                .hasMessage("Forbidden");

        ILoggingEvent event = onlyEvent("HISTORY_DIAGNOSES_SET");
        assertLinkDenied(event, "EMPLOYEE_NOT_HISTORY_OWNER");
    }

    @Test
    void diagnosesSetOnMissingHistoryIsDeniedAndStillNotFound() {
        HistoryRepository historyRepository = mock(HistoryRepository.class);
        when(historyRepository.findById(404)).thenReturn(Optional.empty());
        HistoryDiagnoseServiceImpl service = new HistoryDiagnoseServiceImpl(
                mock(HistoryDiagnoseRepository.class), historyRepository, mock(DiagnoseRepository.class),
                mock(HistoryDiagnoseCache.class), mock(PatientHistoryCache.class));

        assertThatThrownBy(() -> service.setDiagnosesForHistory(7, 404, List.of()))
                .isInstanceOf(EntityNotFoundException.class);

        assertLinkDenied(onlyEvent("HISTORY_DIAGNOSES_SET"), "HISTORY_NOT_FOUND");
    }

    @Test
    void diseasesViewByAnotherEmployeeIsDenied() {
        HistoryRepository historyRepository = mock(HistoryRepository.class);
        when(historyRepository.findById(11)).thenReturn(Optional.of(history(11, 7)));
        HistoryDiseaseServiceImpl service = new HistoryDiseaseServiceImpl(
                mock(HistoryDiseaseRepository.class), historyRepository, mock(DiseaseRepository.class),
                mock(HistoryDiseaseCache.class), mock(PatientHistoryCache.class));

        assertThatThrownBy(() -> service.getDiseasesForHistory(8, 11))
                .isInstanceOf(AccessDeniedException.class);

        assertLinkDenied(onlyEvent("HISTORY_DISEASES_VIEW"), "EMPLOYEE_NOT_HISTORY_OWNER");
    }

    @Test
    void certificateJobPollHidesMissingAndForeignJobsTheSameWay() {
        CertificateJobRepository empty = mock(CertificateJobRepository.class);
        when(empty.findByJobId("j-1")).thenReturn(Optional.empty());
        CertificateJobRepository withForeignJob = mock(CertificateJobRepository.class);
        when(withForeignJob.findByJobId("j-1"))
                .thenReturn(Optional.of(certificateJob("j-1", "doctor1", CertificateJobStatus.PENDING)));

        Throwable missing = catchThrowable(() -> certificateJobService(empty).getForUser("j-1", "nurse2"));
        Throwable notMine = catchThrowable(() -> certificateJobService(withForeignJob).getForUser("j-1", "nurse2"));

        assertThat(missing).isInstanceOf(EntityNotFoundException.class);
        assertThat(notMine).isInstanceOf(EntityNotFoundException.class);
        // 메시지가 다르면 응답만으로 남의 job 이 있는지 알 수 있다. 차이는 이벤트에만 남긴다.
        assertThat(notMine.getMessage()).isEqualTo(missing.getMessage());

        List<ILoggingEvent> events = capture.byAction("CERTIFICATE_JOB_VIEW");
        assertThat(events).extracting(event -> kv(event, "reason_code"))
                .containsExactly("JOB_NOT_FOUND", "JOB_OWNER_MISMATCH");
        assertThat(events).allSatisfy(event -> assertThat(kv(event, "event_type")).isEqualTo("link_validation"));
    }

    @Test
    void certificateSaveJobLinkRecordsWhyNoStatusWasTaken() {
        CertificateJobRepository repository = mock(CertificateJobRepository.class);
        when(repository.findByJobId("mine-pending"))
                .thenReturn(Optional.of(certificateJob("mine-pending", "doctor1", CertificateJobStatus.PENDING)));
        CertificateJob foreignDone = certificateJob("theirs-done", "doctor2", CertificateJobStatus.DONE);
        foreignDone.setLlmStatus("real");
        when(repository.findByJobId("theirs-done")).thenReturn(Optional.of(foreignDone));
        CertificateJobService service = certificateJobService(repository);

        assertThat(service.findLlmStatus(null, "doctor1")).isEmpty();
        assertThat(service.findLlmStatus("mine-pending", "doctor1")).isEmpty();
        assertThat(service.findLlmStatus("theirs-done", "doctor1")).isEmpty();

        assertThat(capture.byAction("CERTIFICATE_SAVE_JOB_LINK"))
                .extracting(event -> kv(event, "reason_code"))
                .containsExactly("JOB_ID_MISSING", "JOB_NOT_DONE", "JOB_OWNER_MISMATCH");
    }

    @Test
    void validationResultForUnknownJobIsASystemEventAndIsDropped() {
        ValidationJobRepository repository = mock(ValidationJobRepository.class);
        ValidationResultRepository resultRepository = mock(ValidationResultRepository.class);
        when(repository.findByJobIdForUpdate("ghost-1")).thenReturn(Optional.empty());
        ValidationJobResultConsumer consumer = new ValidationJobResultConsumer(
                repository, resultRepository, new ObjectMapper());
        Map<String, Object> message = new HashMap<>();
        message.put("jobId", "ghost-1");
        message.put("status", "DONE");

        assertThatCode(() -> consumer.consume(message)).doesNotThrowAnyException();

        verify(repository, never()).save(any());
        verify(resultRepository, never()).save(any());
        ILoggingEvent event = onlyEvent("VALIDATION_JOB_RESULT");
        assertLinkDenied(event, "JOB_NOT_FOUND");
        assertThat(kv(event, "actor_role")).isEqualTo("SYSTEM");
        assertThat(kv(event, "job_id")).isEqualTo("ghost-1");
    }

    @Test
    void certificateResultsThatDoNotFitTheJobAreSystemEvents() {
        CertificateJobRepository repository = mock(CertificateJobRepository.class);
        when(repository.findByJobIdForUpdate("nope")).thenReturn(Optional.empty());
        when(repository.findByJobIdForUpdate("done-1"))
                .thenReturn(Optional.of(certificateJob("done-1", "doctor1", CertificateJobStatus.DONE)));
        when(repository.findByJobIdForUpdate("pending-1"))
                .thenReturn(Optional.of(certificateJob("pending-1", "doctor1", CertificateJobStatus.PENDING)));
        CertificateJobResultConsumer consumer = new CertificateJobResultConsumer(repository, new ObjectMapper());

        consumer.consume(resultMessage("nope", "DONE"));
        consumer.consume(resultMessage("done-1", "RUNNING"));
        consumer.consume(resultMessage("pending-1", "WEIRD"));

        verify(repository, never()).save(any());
        List<ILoggingEvent> events = capture.byAction("CERTIFICATE_JOB_RESULT");
        assertThat(events).extracting(event -> kv(event, "reason_code"))
                .containsExactly("JOB_NOT_FOUND", "JOB_ALREADY_TERMINAL", "STATUS_OUT_OF_CONTRACT");
        assertThat(events).extracting(event -> kv(event, "job_id"))
                .containsExactly("nope", "done-1", "pending-1");
        assertThat(events).allSatisfy(event -> {
            assertThat(kv(event, "event_type")).isEqualTo("link_validation");
            assertThat(kv(event, "actor_role")).isEqualTo("SYSTEM");
        });
    }

    private static CertificateJobService certificateJobService(CertificateJobRepository repository) {
        return new CertificateJobService(repository, mock(RabbitTemplate.class), new ObjectMapper(),
                "certificate.document.request");
    }

    private static CertificateJob certificateJob(String jobId, String requestedBy, CertificateJobStatus status) {
        CertificateJob job = new CertificateJob();
        job.setJobId(jobId);
        job.setRequestedBy(requestedBy);
        job.setStatus(status);
        return job;
    }

    private static Map<String, Object> resultMessage(String jobId, String status) {
        Map<String, Object> message = new HashMap<>();
        message.put("jobId", jobId);
        message.put("status", status);
        return message;
    }
}
