package com.example.bitcomputer.serviceImpl;

import com.example.bitcomputer.Repository.PatientRepository;
import com.example.bitcomputer.config.CacheConfig;
import com.example.bitcomputer.config.CacheErrorHandlingConfig;
import com.example.bitcomputer.entity.Patient;
import com.example.bitcomputer.model.PatientDTO;
import com.example.bitcomputer.service.PatientService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.cache.CacheAutoConfiguration;
import org.springframework.cache.CacheManager;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.junit.jupiter.SpringExtension;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDate;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 환자 조회 캐시(patients-all / patient)와 그 무효화.
 *
 * <p><b>새 테스트 클래스인 이유</b> - {@code .github/ci/exclude-known-failures.init.gradle}
 * 이 {@code PatientServiceImplTest} 를 클래스째 제외한다. 거기에 검증을 넣으면 CI 에서
 * 아예 돌지 않는다.
 */
@ExtendWith(SpringExtension.class)
@ContextConfiguration(classes = {CacheConfig.class, CacheErrorHandlingConfig.class, PatientServiceImpl.class})
@ImportAutoConfiguration(CacheAutoConfiguration.class)
@TestPropertySource(properties = "spring.cache.type=simple")
class PatientServiceImplCacheTest {

    // 인터페이스 타입으로 주입받는다 - 이 최소 컨텍스트는 AopAutoConfiguration 없이
    // CacheAutoConfiguration 만 가져오므로 JDK 인터페이스 프록시가 된다.
    @Autowired
    private PatientService patientService;

    @MockitoBean
    private PatientRepository patientRepository;

    @Autowired
    private CacheManager cacheManager;

    // TestContext 는 같은 설정 시그니처끼리 CacheManager 싱글턴을 재사용한다 - 지우지
    // 않으면 앞 테스트가 채운 캐시가 뒤 테스트로 샌다.
    @BeforeEach
    void clearCaches() {
        cacheManager.getCacheNames()
                .forEach(name -> Objects.requireNonNull(cacheManager.getCache(name)).clear());
    }

    @Test
    void getAllPatientsIsCachedOnSecondCall() {
        when(patientRepository.findAll()).thenReturn(List.of(patient(1, "홍길동", "900102-1234567")));

        List<PatientDTO> first = patientService.getAllPatients();
        List<PatientDTO> second = patientService.getAllPatients();

        assertThat(second).hasSize(1);
        assertThat(second.get(0).getName()).isEqualTo(first.get(0).getName());
        verify(patientRepository, times(1)).findAll();
    }

    @Test
    void searchPatientByIdIsCachedPerId() {
        when(patientRepository.findById(1)).thenReturn(Optional.of(patient(1, "홍길동", "900102-1234567")));
        when(patientRepository.findById(2)).thenReturn(Optional.of(patient(2, "김철수", "910203-1234567")));

        patientService.searchPatientById(1);
        patientService.searchPatientById(1);
        patientService.searchPatientById(2);

        // 같은 id 는 한 번만 DB 를 탄다. 서로 다른 id 가 같은 키를 쓰면 2번 조회가
        // 1번 결과를 돌려받아 여기서 걸린다.
        verify(patientRepository, times(1)).findById(1);
        verify(patientRepository, times(1)).findById(2);
        assertThat(patientService.searchPatientById(2).getName()).isEqualTo("김철수");
    }

    @Test
    void missingPatientIsNotCachedAsAFailure() {
        when(patientRepository.findById(404)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> patientService.searchPatientById(404))
                .isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> patientService.searchPatientById(404))
                .isInstanceOf(ResponseStatusException.class);

        // 404 가 TTL 동안 굳으면, 방금 접수한 환자가 120초 동안 없는 사람이 된다.
        verify(patientRepository, times(2)).findById(404);
    }

    @Test
    void createPatientEvictsTheAllPatientsList() {
        // 접수 화면(WaitingStatus)이 get_all 로 환자 이름을 붙인다 - 신규 접수 직후
        // 목록에 안 보이면 바로 티가 난다.
        when(patientRepository.findAll())
                .thenReturn(List.of(patient(1, "홍길동", "900102-1234567")))
                .thenReturn(List.of(patient(1, "홍길동", "900102-1234567"),
                        patient(2, "김철수", "910203-1234567")));
        when(patientRepository.existsByIdentityNumber("910203-1234567")).thenReturn(false);
        when(patientRepository.save(any(Patient.class))).thenReturn(patient(2, "김철수", "910203-1234567"));

        assertThat(patientService.getAllPatients()).hasSize(1);
        patientService.createPatient(request("김철수", "910203-1234567"));

        assertThat(patientService.getAllPatients())
                .extracting(PatientDTO::getName)
                .contains("김철수");
        verify(patientRepository, times(2)).findAll();
    }

    @Test
    void createPatientEvictsThatPatientEvenWhenTheIdIsNotAnArgument() {
        // 기존 환자 재등록(upsert) 경로다. 요청 본문에는 주민번호만 있고 환자 id 는
        // 조회 결과에서 나온다 - @CacheEvict 키를 #result.id 로 뽑는 이유가 이것이다.
        Patient existing = patient(5, "홍길동", "900102-1234567");
        existing.setPhoneNumber("010-1111-1111");
        Patient updated = patient(5, "홍길동", "900102-1234567");
        updated.setPhoneNumber("010-2222-2222");

        when(patientRepository.findById(5))
                .thenReturn(Optional.of(existing))
                .thenReturn(Optional.of(updated));
        when(patientRepository.existsByIdentityNumber("900102-1234567")).thenReturn(true);
        when(patientRepository.findByIdentityNumber("900102-1234567")).thenReturn(existing);
        when(patientRepository.save(any(Patient.class))).thenReturn(updated);

        assertThat(patientService.searchPatientById(5).getPhoneNumber()).isEqualTo("010-1111-1111");

        PatientDTO changed = request("홍길동", "900102-1234567");
        changed.setPhoneNumber("010-2222-2222");
        patientService.createPatient(changed);

        assertThat(patientService.searchPatientById(5).getPhoneNumber()).isEqualTo("010-2222-2222");
        verify(patientRepository, times(2)).findById(5);
    }

    @Test
    void rejectedCreateDoesNotEvictAnything() {
        // 검증에서 튕긴 요청은 DB 를 바꾸지 않았으므로 캐시도 그대로여야 한다
        // (@CacheEvict 의 beforeInvocation 기본값이 false 라 예외 시 evict 가 없다).
        when(patientRepository.findAll()).thenReturn(List.of(patient(1, "홍길동", "900102-1234567")));

        patientService.getAllPatients();
        assertThatThrownBy(() -> patientService.createPatient(new PatientDTO()))
                .isInstanceOf(ResponseStatusException.class);
        patientService.getAllPatients();

        verify(patientRepository, times(1)).findAll();
        verify(patientRepository, never()).save(any(Patient.class));
    }

    private static Patient patient(int id, String name, String identityNumber) {
        Patient patient = new Patient();
        patient.setId(id);
        patient.setName(name);
        patient.setPhoneNumber("010-0000-0000");
        patient.setIdentityNumber(identityNumber);
        patient.setVisitNumber("V" + id);
        patient.setBirth(LocalDate.of(1990, 1, 2));
        patient.setGender("M");
        return patient;
    }

    private static PatientDTO request(String name, String identityNumber) {
        PatientDTO dto = new PatientDTO();
        dto.setName(name);
        dto.setPhoneNumber("010-0000-0000");
        dto.setIdentityNumber(identityNumber);
        dto.setVisitNumber("V1");
        dto.setBirth(LocalDate.of(1990, 1, 2));
        dto.setGender("M");
        return dto;
    }
}
