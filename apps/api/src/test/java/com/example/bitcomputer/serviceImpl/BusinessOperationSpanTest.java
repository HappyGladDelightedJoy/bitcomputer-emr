package com.example.bitcomputer.serviceImpl;

import ch.qos.logback.classic.spi.ILoggingEvent;
import com.example.bitcomputer.Repository.DeptRepository;
import com.example.bitcomputer.Repository.DiagnoseRepository;
import com.example.bitcomputer.Repository.HistoryDiagnoseRepository;
import com.example.bitcomputer.Repository.HistoryRepository;
import com.example.bitcomputer.cache.HistoryDiagnoseCache;
import com.example.bitcomputer.cache.PatientHistoryCache;
import com.example.bitcomputer.Repository.PatientRepository;
import com.example.bitcomputer.Repository.UserRepository;
import com.example.bitcomputer.Repository.WaitingRepository;
import com.example.bitcomputer.entity.Diagnose;
import com.example.bitcomputer.entity.Employee;
import com.example.bitcomputer.entity.History;
import com.example.bitcomputer.entity.Patient;
import com.example.bitcomputer.entity.Role;
import com.example.bitcomputer.entity.Waiting;
import com.example.bitcomputer.exception.InvalidCredentialsException;
import com.example.bitcomputer.jwt.JwtTokenProvider;
import com.example.bitcomputer.model.HistoryDTO;
import com.example.bitcomputer.model.HistoryDiagnoseDTO;
import com.example.bitcomputer.model.LoginRequestDTO;
import com.example.bitcomputer.model.WaitingDTO;
import com.example.bitcomputer.observability.AuditEventCapture;
import com.example.bitcomputer.observability.RecordingSpan;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

import static com.example.bitcomputer.observability.AuditEventCapture.kv;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 서비스가 에이전트의 현재 스팬에 업무 속성을 붙이는지 본다. 스팬은 RecordingSpan 으로 대신한다.
 */
class BusinessOperationSpanTest {

    private static final int PATIENT_ID = 90417;
    private static final String PATIENT_NAME = "홍길동";
    private static final String IDENTITY_NUMBER = "900101-1234567";

    private final BCryptPasswordEncoder passwordEncoder = new BCryptPasswordEncoder();
    private RecordingSpan span;
    private Scope scope;
    private AuditEventCapture capture;

    @BeforeEach
    void makeSpanCurrent() {
        span = new RecordingSpan();
        scope = Context.root().with(span).makeCurrent();
        capture = new AuditEventCapture();
    }

    @AfterEach
    void closeSpan() {
        capture.close();
        scope.close();
    }

    private UserServiceImpl userService(UserRepository userRepository) {
        return new UserServiceImpl(userRepository, mock(DeptRepository.class), passwordEncoder,
                mock(JwtTokenProvider.class), mock(TokenBlacklistService.class));
    }

    private static LoginRequestDTO login(String username, String password) {
        LoginRequestDTO dto = new LoginRequestDTO();
        dto.setUsername(username);
        dto.setPassword(password);
        return dto;
    }

    private Employee doctor() {
        Employee employee = new Employee();
        employee.setUsername("dr.kim");
        employee.setPassword(passwordEncoder.encode("correct-horse"));
        employee.setRole(Role.DOCTOR);
        return employee;
    }

    @Test
    void successfulLoginRecordsRoleButNotUsername() {
        UserRepository userRepository = mock(UserRepository.class);
        when(userRepository.findByUsername("dr.kim")).thenReturn(doctor());

        userService(userRepository).loginUser(login("dr.kim", "correct-horse"));

        assertThat(span.attributes)
                .containsEntry("emr.operation", "user.login")
                .containsEntry("emr.outcome", "success")
                .containsEntry("emr.actor.role", "DOCTOR");
        ILoggingEvent event = capture.byAction("LOGIN").get(0);
        assertThat(kv(event, "outcome")).isEqualTo("GRANTED");
        assertThat(kv(event, "reason_code")).isEqualTo("OK");
        assertThat(kv(event, "actor_role")).isEqualTo("DOCTOR");
        assertNoUsername();
    }

    @Test
    void unknownUserAndWrongPasswordLookTheSame() {
        UserRepository userRepository = mock(UserRepository.class);
        when(userRepository.findByUsername("dr.kim")).thenReturn(doctor());
        when(userRepository.findByUsername("ghost")).thenReturn(null);
        UserServiceImpl service = userService(userRepository);

        assertThatThrownBy(() -> service.loginUser(login("ghost", "whatever")))
                .isInstanceOf(InvalidCredentialsException.class);
        Object unknownUserReason = span.attributes.get("emr.reason_code");
        assertThat(span.attributes)
                .containsEntry("emr.operation", "user.login")
                .containsEntry("emr.outcome", "failure");

        assertThatThrownBy(() -> service.loginUser(login("dr.kim", "wrong")))
                .isInstanceOf(InvalidCredentialsException.class);
        Object wrongPasswordReason = span.attributes.get("emr.reason_code");

        assertThat(unknownUserReason).isEqualTo("INVALID_CREDENTIALS").isEqualTo(wrongPasswordReason);
        List<ILoggingEvent> events = capture.byAction("LOGIN");
        assertThat(events).hasSize(2).allSatisfy(event -> {
            assertThat(kv(event, "outcome")).isEqualTo("DENIED");
            assertThat(kv(event, "reason_code")).isEqualTo("INVALID_CREDENTIALS");
            assertThat(kv(event, "actor_role")).isEqualTo("ANONYMOUS");
        });
        assertNoUsername();
    }

    @Test
    void patientLookupRecordsOutcomeWithoutPatientData() {
        PatientRepository patientRepository = mock(PatientRepository.class);
        Patient patient = new Patient();
        patient.setId(PATIENT_ID);
        patient.setName(PATIENT_NAME);
        patient.setIdentityNumber(IDENTITY_NUMBER);
        patient.setBirth(LocalDate.of(1990, 1, 1));
        when(patientRepository.findById(PATIENT_ID)).thenReturn(Optional.of(patient));

        new PatientServiceImpl(patientRepository).searchPatientById(PATIENT_ID);

        assertThat(span.attributes)
                .containsEntry("emr.operation", "patient.lookup")
                .containsEntry("emr.outcome", "success");
        assertNoPatientData();
    }

    @Test
    void missingPatientIsPatientNotFound() {
        PatientRepository patientRepository = mock(PatientRepository.class);
        when(patientRepository.findById(PATIENT_ID)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> new PatientServiceImpl(patientRepository).searchPatientById(PATIENT_ID))
                .isInstanceOf(ResponseStatusException.class);

        assertThat(span.attributes)
                .containsEntry("emr.operation", "patient.lookup")
                .containsEntry("emr.outcome", "failure")
                .containsEntry("emr.reason_code", "PATIENT_NOT_FOUND");
        assertNoPatientData();
    }

    @Test
    void waitingRegistrationIsReceptionRegister() {
        WaitingRepository waitingRepository = mock(WaitingRepository.class);
        when(waitingRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        WaitingDTO dto = new WaitingDTO();
        dto.setPatientId(PATIENT_ID);
        dto.setDeptId(1);

        new WaitingServiceImpl(waitingRepository, mock(DeptRepository.class), mock(JwtTokenProvider.class))
                .registerWaiting(dto);

        assertThat(span.attributes)
                .containsEntry("emr.operation", "reception.register")
                .containsEntry("emr.outcome", "success");
        assertNoPatientData();
    }

    @Test
    void waitingListWithoutFilterIsReceptionListWithTotalItemCount() {
        WaitingRepository waitingRepository = mock(WaitingRepository.class);
        Waiting waitingEntry = new Waiting();
        waitingEntry.setState("waiting");
        Waiting completedEntry = new Waiting();
        completedEntry.setState("completed");
        when(waitingRepository.findAll()).thenReturn(List.of(waitingEntry, completedEntry));

        new WaitingServiceImpl(waitingRepository, mock(DeptRepository.class), mock(JwtTokenProvider.class))
                .getWaitingList();

        // 필터가 없으면 itemCount 는 테이블 전체 행 수와 같다(completed 포함).
        assertThat(span.attributes)
                .containsEntry("emr.operation", "reception.list")
                .containsEntry("emr.outcome", "success")
                .containsEntry("emr.item.count", 2L);
        assertNoPatientData();
    }

    @Test
    void waitingListWithStateFilterIsReceptionListWithFilteredItemCount() {
        WaitingRepository waitingRepository = mock(WaitingRepository.class);
        Waiting completedEntry = new Waiting();
        completedEntry.setState("completed");
        when(waitingRepository.findByStateIn(List.of("completed"))).thenReturn(List.of(completedEntry));

        new WaitingServiceImpl(waitingRepository, mock(DeptRepository.class), mock(JwtTokenProvider.class))
                .getWaitingList(List.of("completed"));

        // state 필터를 주면 itemCount 는 findAll() 전체가 아니라 필터를 통과한 건수다.
        assertThat(span.attributes)
                .containsEntry("emr.operation", "reception.list")
                .containsEntry("emr.outcome", "success")
                .containsEntry("emr.item.count", 1L);
        verify(waitingRepository, never()).findAll();
        assertNoPatientData();
    }

    @Test
    void waitingListWithEmptyStateFilterFallsBackToFindAll() {
        WaitingRepository waitingRepository = mock(WaitingRepository.class);
        when(waitingRepository.findAll()).thenReturn(List.of());

        new WaitingServiceImpl(waitingRepository, mock(DeptRepository.class), mock(JwtTokenProvider.class))
                .getWaitingList(List.of());

        assertThat(span.attributes)
                .containsEntry("emr.operation", "reception.list")
                .containsEntry("emr.outcome", "success")
                .containsEntry("emr.item.count", 0L);
        verify(waitingRepository, never()).findByStateIn(anyList());
    }

    @Test
    void historyWriteIsTreatmentHistoryCreate() {
        HistoryRepository historyRepository = mock(HistoryRepository.class);
        when(historyRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        HistoryDTO dto = new HistoryDTO();
        dto.setEmployeeId(7);
        dto.setPatientId(PATIENT_ID);
        dto.setDeptId(1);

        new HistoryServiceImpl(historyRepository, mock(PatientRepository.class),
                mock(PatientHistoryCache.class)).writeHistory(dto);

        assertThat(span.attributes)
                .containsEntry("emr.operation", "treatment.history_create")
                .containsEntry("emr.outcome", "success");
        assertNoPatientData();
    }

    @Test
    void prescriptionsSetCountsSavedItems() {
        HistoryRepository historyRepository = mock(HistoryRepository.class);
        History history = new History();
        history.setId(11);
        history.setEmployeeId(7);
        history.setPatientId(PATIENT_ID);
        when(historyRepository.findById(11)).thenReturn(Optional.of(history));
        DiagnoseRepository diagnoseRepository = mock(DiagnoseRepository.class);
        when(diagnoseRepository.findById(1)).thenReturn(Optional.of(diagnose("P1")));
        when(diagnoseRepository.findById(2)).thenReturn(Optional.of(diagnose("P2")));
        HistoryDiagnoseRepository historyDiagnoseRepository = mock(HistoryDiagnoseRepository.class);
        when(historyDiagnoseRepository.saveAll(anyList())).thenAnswer(inv -> inv.getArgument(0));

        new HistoryDiagnoseServiceImpl(historyDiagnoseRepository, historyRepository, diagnoseRepository,
                mock(HistoryDiagnoseCache.class), mock(PatientHistoryCache.class))
                .setDiagnosesForHistory(7, 11, List.of(diagnoseRef(1), diagnoseRef(2)));

        assertThat(span.attributes)
                .containsEntry("emr.operation", "treatment.prescriptions_set")
                .containsEntry("emr.outcome", "success")
                .containsEntry("emr.item.count", 2L);
        assertThat(capture.events()).isEmpty();
        assertNoPatientData();
    }

    private static Diagnose diagnose(String code) {
        Diagnose diagnose = new Diagnose();
        diagnose.setCode(code);
        diagnose.setName("약-" + code);
        diagnose.setDose(1);
        diagnose.setTime(1);
        diagnose.setDays(1);
        return diagnose;
    }

    private static HistoryDiagnoseDTO diagnoseRef(int id) {
        HistoryDiagnoseDTO dto = new HistoryDiagnoseDTO();
        dto.setId(id);
        return dto;
    }

    private void assertNoPatientData() {
        assertThat(span.attributes.keySet()).noneMatch(key -> key.contains("patient"));
        assertThat(span.attributes.values()).allSatisfy(value -> assertThat(String.valueOf(value))
                .doesNotContain(PATIENT_NAME)
                .doesNotContain(IDENTITY_NUMBER)
                .doesNotContain(String.valueOf(PATIENT_ID)));
    }

    private void assertNoUsername() {
        assertThat(span.attributes.values()).allSatisfy(value ->
                assertThat(String.valueOf(value)).doesNotContain("dr.kim").doesNotContain("ghost"));
        assertThat(capture.events()).allSatisfy(event -> {
            assertThat(event.getKeyValuePairs()).noneMatch(pair -> String.valueOf(pair.value).contains("dr.kim"));
            assertThat(event.getFormattedMessage()).doesNotContain("dr.kim");
        });
    }
}
