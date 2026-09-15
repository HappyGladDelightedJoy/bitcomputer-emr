package com.example.bitcomputer.observability;

import ch.qos.logback.classic.spi.ILoggingEvent;
import com.example.bitcomputer.Repository.PatientRepository;
import com.example.bitcomputer.config.CookieFactory;
import com.example.bitcomputer.config.TestRabbitConfig;
import com.example.bitcomputer.config.TestRedisConfig;
import com.example.bitcomputer.entity.Patient;
import com.example.bitcomputer.entity.Role;
import com.example.bitcomputer.jwt.JwtTokenProvider;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import java.time.LocalDate;
import java.util.List;

import static com.example.bitcomputer.observability.AuditEventCapture.kv;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 필터 체인(권한·CSRF·인증 없음)과 AuditInterceptor 가 emr.audit 이벤트를 남기는지 실제 요청으로 본다.
 * DB 원장 기록은 AuditLogTest 가 본다.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import({TestRedisConfig.class, TestRabbitConfig.class})
class AuthorizationAuditEventsTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private JwtTokenProvider jwtTokenProvider;
    @Autowired private PatientRepository patientRepository;

    private AuditEventCapture capture;

    private Cookie cookieFor(Role role, String username) {
        return new Cookie(CookieFactory.ACCESS_TOKEN_COOKIE, jwtTokenProvider.generateAccessToken(username, role));
    }

    @BeforeEach
    void openCapture() {
        capture = new AuditEventCapture();
    }

    @AfterEach
    void closeCapture() {
        capture.close();
    }

    @Test
    void roleDenialIsAnAccessDeniedEvent() throws Exception {
        mockMvc.perform(get("/api/audit/logs").cookie(cookieFor(Role.NURSE, "nurse.park")))
               .andExpect(status().isForbidden());

        List<ILoggingEvent> events = capture.byAction("ACCESS_DENIED");
        assertThat(events).hasSize(1);
        assertThat(kv(events.get(0), "event_type")).isEqualTo("audit");
        assertThat(kv(events.get(0), "outcome")).isEqualTo("DENIED");
        assertThat(kv(events.get(0), "reason_code")).isEqualTo("ROLE_NOT_PERMITTED");
        assertThat(kv(events.get(0), "actor_role")).isEqualTo("NURSE");
    }

    @Test
    void missingCsrfTokenIsACsrfRejectedEvent() throws Exception {
        mockMvc.perform(post("/api/patients/get_patient_id")
                       .cookie(cookieFor(Role.DOCTOR, "dr.kim"))
                       .contentType("application/json")
                       .content("{}"))
               .andExpect(status().isForbidden());

        List<ILoggingEvent> events = capture.byAction("CSRF_REJECTED");
        assertThat(events).hasSize(1);
        assertThat(kv(events.get(0), "outcome")).isEqualTo("DENIED");
        assertThat(kv(events.get(0), "reason_code")).isEqualTo("CSRF_TOKEN_MISSING");
        assertThat(kv(events.get(0), "actor_role")).isEqualTo("DOCTOR");
    }

    @Test
    void auditedEndpointCarriesTheHttpStatusAsReason() throws Exception {
        mockMvc.perform(get("/api/patients/999999").cookie(cookieFor(Role.DOCTOR, "dr.kim")))
               .andExpect(status().isNotFound());

        Patient saved = patientRepository.save(patient());
        mockMvc.perform(get("/api/patients/" + saved.getId()).cookie(cookieFor(Role.DOCTOR, "dr.kim")))
               .andExpect(status().isOk());

        List<ILoggingEvent> events = capture.byAction("PATIENT_VIEW");
        assertThat(events).hasSize(2);
        assertThat(kv(events.get(0), "outcome")).isEqualTo("DENIED");
        assertThat(kv(events.get(0), "reason_code")).isEqualTo("HTTP_404");
        assertThat(kv(events.get(0), "actor_role")).isEqualTo("DOCTOR");
        assertThat(kv(events.get(1), "outcome")).isEqualTo("GRANTED");
        assertThat(kv(events.get(1), "reason_code")).isEqualTo("OK");
    }

    @Test
    void requestWithoutTokenIsAnAuthenticationRequiredEvent() throws Exception {
        mockMvc.perform(get("/api/patients/get_role"))
               .andExpect(status().isUnauthorized());

        List<ILoggingEvent> events = capture.byAction("AUTHENTICATION_REQUIRED");
        assertThat(events).hasSize(1);
        assertThat(kv(events.get(0), "outcome")).isEqualTo("DENIED");
        assertThat(kv(events.get(0), "reason_code")).isEqualTo("NO_VALID_TOKEN");
        assertThat(kv(events.get(0), "actor_role")).isEqualTo("ANONYMOUS");
    }

    @Test
    void eventsCarryNeitherPatientIdNorUsername() throws Exception {
        Patient saved = patientRepository.save(patient());
        String patientId = String.valueOf(saved.getId());

        mockMvc.perform(get("/api/patients/" + patientId).cookie(cookieFor(Role.DOCTOR, "dr.kim")))
               .andExpect(status().isOk());
        mockMvc.perform(get("/api/patients/999999").cookie(cookieFor(Role.DOCTOR, "dr.kim")))
               .andExpect(status().isNotFound());

        assertThat(capture.events()).isNotEmpty();
        for (ILoggingEvent event : capture.events()) {
            assertThat(event.getKeyValuePairs()).allSatisfy(pair -> {
                String value = String.valueOf(pair.value);
                assertThat(value).isNotEqualTo(patientId).isNotEqualTo("999999").doesNotContain("dr.kim");
            });
            assertThat(event.getFormattedMessage())
                    .doesNotContain("dr.kim")
                    .doesNotContain("/api/patients");
        }
    }

    private Patient patient() {
        Patient patient = new Patient();
        patient.setName("환자");
        patient.setPhoneNumber("010-0000-0000");
        patient.setIdentityNumber("audit-event-" + System.nanoTime());
        patient.setVisitNumber("V1");
        patient.setBirth(LocalDate.of(1990, 1, 1));
        patient.setGender("M");
        return patient;
    }
}
