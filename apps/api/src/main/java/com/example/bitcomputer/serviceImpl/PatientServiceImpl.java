package com.example.bitcomputer.serviceImpl;

import com.example.bitcomputer.Repository.PatientRepository;
import com.example.bitcomputer.cache.CacheNames;
import com.example.bitcomputer.entity.Employee;
import com.example.bitcomputer.entity.Patient;
import com.example.bitcomputer.entity.Role;
import com.example.bitcomputer.model.PatientDTO;
import com.example.bitcomputer.observability.BusinessSpan;
import com.example.bitcomputer.observability.DomainRuleMetrics;
import com.example.bitcomputer.service.PatientService;

import org.springframework.cache.annotation.CacheEvict;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.cache.annotation.Caching;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.stream.Collectors;

@Service
public class PatientServiceImpl implements PatientService {

    private final PatientRepository patientRepository;

    public PatientServiceImpl(PatientRepository patientRepository) {
        this.patientRepository = patientRepository;
    }

    /**
     * 읽기가 아니라 upsert 다 - 캐시하지 않고 <b>지우기만</b> 한다.
     *
     * <p>키를 {@code #result.id} 에서 뽑는 이유: 기존 환자 갱신 경로(주민번호가 이미 있는
     * 경우)는 id 가 인자에 없다. 요청 본문에는 주민번호만 있고 환자 id 는 조회 결과에서
     * 나온다. {@code beforeInvocation} 기본값(false)이라 evict 는 메서드가 정상 반환한
     * 뒤 실행되고, 그때 {@code #result} 가 바인딩돼 있다(예외로 끝나면 쓰기도 없었으므로
     * 지울 것도 없다).
     */
    @Caching(evict = {
            @CacheEvict(cacheNames = CacheNames.PATIENT,
                    key = "T(com.example.bitcomputer.cache.CacheKeys).id(#result.id)"),
            @CacheEvict(cacheNames = CacheNames.PATIENTS_ALL, key = "'all'")
    })
    @Override
    public PatientDTO createPatient(PatientDTO request) {
        BusinessSpan.operation("reception.patient_register");
        validateRequest(request);

        if (patientRepository.existsByIdentityNumber(request.getIdentityNumber())) {
            Patient existing = patientRepository.findByIdentityNumber(request.getIdentityNumber());
            boolean changed = false;

            // 같은 환자 재등록 시 최신 입력값을 보정해서 재사용한다.
            if (StringUtils.hasText(request.getVisitNumber())
                    && !request.getVisitNumber().equals(existing.getVisitNumber())) {
                existing.setVisitNumber(request.getVisitNumber());
                changed = true;
            }
            if (StringUtils.hasText(request.getPhoneNumber())
                    && !request.getPhoneNumber().equals(existing.getPhoneNumber())) {
                existing.setPhoneNumber(request.getPhoneNumber());
                changed = true;
            }

            if (changed) {
                existing = patientRepository.save(existing);
            }
            BusinessSpan.success();
            return mapToDto(existing);
        }

        Patient patient = new Patient();
        patient.setName(request.getName());
        patient.setPhoneNumber(request.getPhoneNumber());
        patient.setIdentityNumber(request.getIdentityNumber());
        patient.setVisitNumber(request.getVisitNumber());
        patient.setBirth(request.getBirth());
        patient.setGender(request.getGender());

        Patient saved = patientRepository.save(patient);

        BusinessSpan.success();
        return mapToDto(saved);
    }

    // 없는 환자는 ResponseStatusException(404)로 끝나고, @Cacheable 은 예외를 캐시하지
    // 않는다 - 404 가 TTL 동안 굳지 않는다.
    @Cacheable(cacheNames = CacheNames.PATIENT,
            key = "T(com.example.bitcomputer.cache.CacheKeys).id(#id)")
    @Override
    public PatientDTO searchPatientById(int id) {
        BusinessSpan.operation("patient.lookup");
        Patient patient = patientRepository.findById(id)
                .orElseThrow(() -> {
                    BusinessSpan.failure("PATIENT_NOT_FOUND");
                    return new ResponseStatusException(HttpStatus.NOT_FOUND, "Patient not found with id " + id);
                });
        BusinessSpan.success();
        return mapToDto(patient);
    }

    @Override
    public PatientDTO searchPatientByIdentityNumber(String identityNumber) {
        BusinessSpan.operation("patient.lookup");
        if (!patientRepository.existsByIdentityNumber(identityNumber)) {
            BusinessSpan.failure("PATIENT_NOT_FOUND");
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Patient not found with identityNumber " + identityNumber);
        }
        Patient patient = patientRepository.findByIdentityNumber(identityNumber);
        BusinessSpan.success();
        return mapToDto(patient);
    }

    /**
     * 이번 PR 에서 가장 이득이 큰 대상이다. PR #25 이후 대기 화면(WaitingStatus - 대시보드에
     * 환자접수/진료실로 두 번 마운트된다)과 진단서 화면(CertificatePatientSearch)이 열릴
     * 때마다 전 환자를 내려받는다.
     *
     * <p>인자가 없으므로 키는 고정 문자열 하나다. 값에 전 환자의 주민등록번호가 들어간다는
     * 점은 PR 본문에 적어 둔다.
     */
    @Cacheable(cacheNames = CacheNames.PATIENTS_ALL, key = "'all'")
    @Override
    public List<PatientDTO> getAllPatients() {
        BusinessSpan.operation("patient.list");
        List<Patient> patients = patientRepository.findAll();
        BusinessSpan.itemCount(patients.size());
        BusinessSpan.success();
        return patients.stream()
                .map(this::mapToDto)
                .collect(Collectors.toList());
    }

    private void validateRequest(PatientDTO request) {
        try {
            requireFields(request);
        } catch (ResponseStatusException e) {
            DomainRuleMetrics.rejected("patient", "required_field_missing");
            throw e;
        }
    }

    private void requireFields(PatientDTO request) {
        if (request == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "요청 본문이 필요합니다.");
        }

        if (!StringUtils.hasText(request.getName())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "이름은 필수입니다.");
        }
        if (!StringUtils.hasText(request.getPhoneNumber())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "연락처는 필수입니다.");
        }
        if (!StringUtils.hasText(request.getIdentityNumber())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "주민등록번호는 필수입니다.");
        }
        if (!StringUtils.hasText(request.getVisitNumber())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "내원번호는 필수입니다.");
        }
        if (request.getBirth() == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "생년월일은 필수입니다.");
        }
        if (!StringUtils.hasText(request.getGender())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "성별은 필수입니다.");
        }
    }

    private PatientDTO mapToDto(Patient patient) {
        PatientDTO dto = new PatientDTO();
        dto.setId(patient.getId());
        dto.setName(patient.getName());
        dto.setPhoneNumber(patient.getPhoneNumber());
        dto.setIdentityNumber(patient.getIdentityNumber());
        dto.setVisitNumber(patient.getVisitNumber());
        dto.setBirth(patient.getBirth());
        dto.setGender(patient.getGender());
        return dto;
    }
}
