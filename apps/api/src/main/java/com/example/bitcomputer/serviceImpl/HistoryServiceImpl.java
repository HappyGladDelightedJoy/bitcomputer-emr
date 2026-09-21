package com.example.bitcomputer.serviceImpl;

import com.example.bitcomputer.Repository.HistoryRepository;
import com.example.bitcomputer.Repository.PatientRepository;
import com.example.bitcomputer.cache.PatientHistoryCache;
import com.example.bitcomputer.entity.History;
import com.example.bitcomputer.entity.Patient;
import com.example.bitcomputer.model.HistoryDTO;
import com.example.bitcomputer.model.PatientDTO;
import com.example.bitcomputer.model.WriteHistoryDTO;
import com.example.bitcomputer.observability.BusinessSpan;
import com.example.bitcomputer.service.HistoryService;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

import jakarta.persistence.EntityNotFoundException;

@Service
public class HistoryServiceImpl implements HistoryService {

    private final HistoryRepository historyRepository;
    private final PatientRepository patientRepository;
    private final PatientHistoryCache patientHistoryCache;

    public HistoryServiceImpl(HistoryRepository historyRepository,
                              PatientRepository patientRepository,
                              PatientHistoryCache patientHistoryCache) {
        this.historyRepository = historyRepository;
        this.patientRepository = patientRepository;
        this.patientHistoryCache = patientHistoryCache;
    }

    @Override
    public HistoryDTO writeHistory(HistoryDTO request) {
        BusinessSpan.operation("treatment.history_create");
        History history = mapToEntity(request);
        History saved = historyRepository.save(history);
        evictHistoryList(saved.getPatientId());
        BusinessSpan.success();
        return mapToDto(saved);
    }

    @Override
    public HistoryDTO updateHistory(int id, HistoryDTO request) {
        BusinessSpan.operation("treatment.history_update");
        History history = historyRepository.findById(id)
                .orElseThrow(() -> {
                    BusinessSpan.failure("HISTORY_NOT_FOUND");
                    return new EntityNotFoundException("History not found with id " + id);
                });

        // patientId 를 바꿀 수 있는 경로다 - 바꾸기 전 값을 미리 잡아 둬야 옛 환자 목록도 지운다.
        int previousPatientId = history.getPatientId();

        if (request.getEmployeeId() != null) {
            history.setEmployeeId(request.getEmployeeId());
        }
        if (request.getPatientId() != null) {
            history.setPatientId(request.getPatientId());
        }
        if (request.getDeptId() != null) {
            history.setDeptId(request.getDeptId());
        }
        if (request.getSymptomDetail() != null) {
            history.setSymptomDetail(request.getSymptomDetail());
        }
        if (request.getMemo() != null) {
            history.setMemo(request.getMemo());
        }
        if (request.getEntryDate() != null) {
            history.setEntryDate(convertToLocalDateTime(request.getEntryDate()));
        }

        History saved = historyRepository.save(history);
        evictHistoryList(previousPatientId, saved.getPatientId());
        BusinessSpan.success();
        return mapToDto(saved);
    }

    private History mapToEntity(HistoryDTO dto) {
        History history = new History();
        history.setEmployeeId(Objects.requireNonNull(dto.getEmployeeId(), "employeeId must not be null"));
        history.setPatientId(Objects.requireNonNull(dto.getPatientId(), "patientId must not be null"));
        history.setDeptId(Objects.requireNonNull(dto.getDeptId(), "deptId must not be null"));
        history.setSymptomDetail(dto.getSymptomDetail());
        history.setMemo(dto.getMemo());
        history.setEntryDate(convertToLocalDateTime(dto.getEntryDate()));
        return history;
    }

    // 캐시에 들어가는 값과 쓰기 응답이 같은 모양이어야 하므로 매핑은 한 곳에만 둔다.
    private HistoryDTO mapToDto(History history) {
        return PatientHistoryCache.toDto(history);
    }

    /**
     * 그 환자의 진료 기록 목록 캐시를 지운다. updateHistory 는 patientId 자체를 바꿀 수
     * 있어서 옛 환자와 새 환자 둘 다 지워야 한다 - 안 지우면 옛 환자 목록에 옮겨 간 기록이
     * TTL 동안 남는다.
     */
    private void evictHistoryList(int patientId) {
        patientHistoryCache.evict(patientId);
    }

    private void evictHistoryList(int previousPatientId, int currentPatientId) {
        patientHistoryCache.evict(previousPatientId);
        if (currentPatientId != previousPatientId) {
            patientHistoryCache.evict(currentPatientId);
        }
    }

    //Description: 로그인한 직원이 조건에 따라 환자의 진료 기록을 검색. 검색 성공 시, 조건에 맞는 진료 기록 목록을 반환.
    @Override
    public Map<String, Object> searchHistory(int patientId, LocalDate startDate, LocalDate endDate) {
        BusinessSpan.operation("treatment.history_search");
        Patient patient = patientRepository.findById(patientId)
                .orElseThrow(() -> {
                    BusinessSpan.failure("PATIENT_NOT_FOUND");
                    return new EntityNotFoundException("Patient not found with id " + patientId);
                });

        // 기간은 캐시 키에 넣지 않는다 - 환자별 전체 목록 하나를 캐시하고 여기서 거른다.
        // 이유는 PatientHistoryCache 주석 참고(화면마다 기간이 달라 적중률이 흩어지고,
        // 무엇보다 쓰기 때 지워야 할 키를 열거할 수 없다).
        List<HistoryDTO> histories = patientHistoryCache.findAllByPatientId(patientId).stream()
                .filter(history -> PatientHistoryCache.withinRange(history.getEntryDate(), startDate, endDate))
                .collect(Collectors.toList());
        BusinessSpan.itemCount(histories.size());
        BusinessSpan.success();

        java.util.Map<String, Object> result = new java.util.HashMap<>();
        result.put("patientId", patient.getId());
        result.put("histories", histories);
        return result;
    }

    @Override
    public HistoryDTO writeHistory(WriteHistoryDTO request) {
        BusinessSpan.operation("treatment.history_create");
        History history = new History();
        history.setEmployeeId(request.getEmployeeId());
        history.setPatientId(request.getPatientId());
        history.setDeptId(request.getDeptId());
        history.setSymptomDetail(request.getSymptomDetail());
        history.setMemo(request.getMemo());
        history.setEntryDate(convertToLocalDateTime(request.getEntryDate()));

        History saved = historyRepository.save(history);
        evictHistoryList(saved.getPatientId());
        BusinessSpan.success();
        return mapToDto(saved);
    }

    @Override
    public HistoryDTO updateHistory(int id, WriteHistoryDTO request) {
        BusinessSpan.operation("treatment.history_update");
        History history = historyRepository.findById(id)
                .orElseThrow(() -> {
                    BusinessSpan.failure("HISTORY_NOT_FOUND");
                    return new EntityNotFoundException("History not found with id " + id);
                });
        // 이 경로도 patientId 를 바꿀 수 있다 - 바꾸기 전 값을 미리 잡는다.
        int previousPatientId = history.getPatientId();
        history.setEmployeeId(request.getEmployeeId());
        history.setPatientId(request.getPatientId());
        history.setDeptId(request.getDeptId());
        history.setSymptomDetail(request.getSymptomDetail());
        history.setMemo(request.getMemo());
        history.setEntryDate(convertToLocalDateTime(request.getEntryDate()));
        History saved = historyRepository.save(history);
        evictHistoryList(previousPatientId, saved.getPatientId());
        BusinessSpan.success();
        return mapToDto(saved);
    }

    private LocalDateTime convertToLocalDateTime(LocalDate entryDate) {
        if (entryDate == null) {
            return LocalDateTime.now();
        }

        return entryDate.atStartOfDay();
    }

    private PatientDTO mapPatientToDto(Patient patient) {
        PatientDTO dto = new PatientDTO();
        dto.setId(patient.getId());
        dto.setName(patient.getName());
        dto.setPhoneNumber(patient.getPhoneNumber());
        dto.setIdentityNumber(patient.getIdentityNumber());
        dto.setBirth(patient.getBirth());
        dto.setGender(patient.getGender());
        return dto;
    }

}

