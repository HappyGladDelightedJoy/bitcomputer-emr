package com.example.bitcomputer.serviceImpl;

import com.example.bitcomputer.Repository.HistoryDiseaseRepository;
import com.example.bitcomputer.Repository.HistoryRepository;
import com.example.bitcomputer.Repository.DiseaseRepository;
import com.example.bitcomputer.cache.HistoryDiseaseCache;
import com.example.bitcomputer.cache.PatientHistoryCache;
import com.example.bitcomputer.entity.Disease;
import com.example.bitcomputer.entity.History;
import com.example.bitcomputer.entity.HistoryDisease;
import com.example.bitcomputer.model.HistoryDiseaseDTO;
import com.example.bitcomputer.observability.AuditEvents;
import com.example.bitcomputer.observability.BusinessSpan;
import com.example.bitcomputer.observability.DomainRuleMetrics;
import com.example.bitcomputer.service.HistoryDiseaseService;
import jakarta.persistence.EntityNotFoundException;
import jakarta.transaction.Transactional;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.stream.Collectors;

@Service
public class HistoryDiseaseServiceImpl implements HistoryDiseaseService {

    private static final String ACTION_SET = "HISTORY_DISEASES_SET";
    private static final String ACTION_ADD = "HISTORY_DISEASE_ADD";
    private static final String ACTION_VIEW = "HISTORY_DISEASES_VIEW";

    private final HistoryDiseaseRepository historyDiseaseRepository;
    private final HistoryRepository historyRepository;
    private final DiseaseRepository diseaseRepository;
    private final HistoryDiseaseCache historyDiseaseCache;
    private final PatientHistoryCache patientHistoryCache;

    public HistoryDiseaseServiceImpl(
            HistoryDiseaseRepository historyDiseaseRepository,
            HistoryRepository historyRepository,
            DiseaseRepository diseaseRepository,
            HistoryDiseaseCache historyDiseaseCache,
            PatientHistoryCache patientHistoryCache) {
        this.historyDiseaseRepository = historyDiseaseRepository;
        this.historyRepository = historyRepository;
        this.diseaseRepository = diseaseRepository;
        this.historyDiseaseCache = historyDiseaseCache;
        this.patientHistoryCache = patientHistoryCache;
    }

    @Override
    @Transactional
    public List<HistoryDiseaseDTO> setDiseasesForHistory(int employeeId, int historyId, List<HistoryDiseaseDTO> diseases) {
        BusinessSpan.operation("treatment.diseases_set");
        History history = historyRepository.findById(historyId)
                .orElseThrow(() -> {
                    denyLink(ACTION_SET, "HISTORY_NOT_FOUND");
                    return new EntityNotFoundException("History not found with id " + historyId);
                });

        if (history.getEmployeeId() != employeeId) {
            denyLink(ACTION_SET, "EMPLOYEE_NOT_HISTORY_OWNER");
            throw new org.springframework.security.access.AccessDeniedException("Forbidden");
        }

        historyDiseaseRepository.deleteByHistoryId(history.getId());

        List<HistoryDisease> toSave = diseases.stream()
                .map(dto -> {
                    HistoryDisease entity = new HistoryDisease();
                    entity.setHistoryId(history.getId());
                    entity.setDegree(dto.getDegree());

                    String code = dto.getCode();
                    if (code == null || code.isBlank()) {
                        throw new IllegalArgumentException("Disease code must not be null or blank");
                    }
                    entity.setCode(code);

                    String name = dto.getName();
                    if (name == null || name.isBlank()) {
                        name = diseaseRepository.findByCode(code)
                                .orElseThrow(() -> {
                                    denyLink(ACTION_SET, "DISEASE_NOT_FOUND");
                                    return new EntityNotFoundException("Disease Name not found with code " + code);
                                })
                                .getName();
                    }
                    entity.setName(name);

                    return entity;
                })
                .collect(Collectors.toList());

        List<HistoryDisease> saved = historyDiseaseRepository.saveAll(toSave);
        history.setSymptomDetail(formatDiseasesForHistory(saved));
        evictAfterWrite(history);

        BusinessSpan.itemCount(saved.size());
        BusinessSpan.success();
        return saved.stream().map(this::toDto).collect(Collectors.toList());
    }

    @Override
    @Transactional
    public HistoryDiseaseDTO addDiseaseById(int employeeId, int historyId, int diseaseId, String degree) {
        BusinessSpan.operation("treatment.disease_add");
        History history = historyRepository.findById(historyId)
                .orElseThrow(() -> {
                    denyLink(ACTION_ADD, "HISTORY_NOT_FOUND");
                    return new EntityNotFoundException("History not found with id " + historyId);
                });

        if (history.getEmployeeId() != employeeId) {
            denyLink(ACTION_ADD, "EMPLOYEE_NOT_HISTORY_OWNER");
            throw new org.springframework.security.access.AccessDeniedException("Forbidden");
        }

        Disease disease = diseaseRepository.findById(diseaseId)
                .orElseThrow(() -> {
                    denyLink(ACTION_ADD, "DISEASE_NOT_FOUND");
                    return new EntityNotFoundException("Disease not found with id " + diseaseId);
                });

        List<HistoryDisease> existing = historyDiseaseRepository.findByHistoryId(historyId);
        boolean alreadyExists = existing.stream()
                .anyMatch(hd -> hd.getCode().equals(disease.getCode()));
        
        if (alreadyExists) {
            DomainRuleMetrics.rejected("history_disease", "duplicate_code");
            throw new IllegalArgumentException("Disease already exists for this history");
        }

        HistoryDisease entity = new HistoryDisease();
        entity.setHistoryId(history.getId());
        entity.setCode(disease.getCode());
        entity.setName(disease.getName());
        entity.setDegree(degree);

        HistoryDisease saved = historyDiseaseRepository.save(entity);
        List<HistoryDisease> currentDiseases = historyDiseaseRepository.findByHistoryId(historyId);
        history.setSymptomDetail(formatDiseasesForHistory(currentDiseases));
        evictAfterWrite(history);

        BusinessSpan.success();
        return toDto(saved);
    }

    @Override
    @Transactional
    public List<HistoryDiseaseDTO> getDiseasesForHistory(int employeeId, int historyId) {
        BusinessSpan.operation("treatment.diseases_view");
        History history = historyRepository.findById(historyId)
                .orElseThrow(() -> {
                    denyLink(ACTION_VIEW, "HISTORY_NOT_FOUND");
                    return new EntityNotFoundException("History not found with id " + historyId);
                });

        if (history.getEmployeeId() != employeeId) {
            denyLink(ACTION_VIEW, "EMPLOYEE_NOT_HISTORY_OWNER");
            throw new org.springframework.security.access.AccessDeniedException("Forbidden");
        }

        // 소유자 검사와 거부 감사는 위에 그대로 남고, 여기서부터가 캐시 대상이다.
        // 별도 빈을 거치지 않으면(= 이 클래스 메서드에 바로 @Cacheable 을 걸면) 적중 시
        // 위의 검사와 AuditEvents.linkDenied 가 통째로 건너뛰어진다.
        List<HistoryDiseaseDTO> result = historyDiseaseCache.findByHistoryId(historyId);
        BusinessSpan.success();
        return result;
    }

    /**
     * 상병을 바꾸면 두 캐시가 스테일이 된다.
     * <ol>
     *   <li>그 진료 기록의 상병 목록.</li>
     *   <li>그 <b>환자</b>의 진료 기록 목록 - 이 메서드들이 @Transactional 더티체킹으로
     *       {@code history.symptomDetail} 을 바꾸므로 HistoryDTO 내용이 달라진다.</li>
     * </ol>
     * 둘 다 @CacheEvict 가 붙은 별도 빈을 거치므로, Redis 가 죽어도 CacheErrorHandler 가
     * 예외를 삼키고 emr.cache.error 를 올린다 - 이미 커밋된 쓰기가 500 으로 나가지 않는다.
     */
    private void evictAfterWrite(History history) {
        historyDiseaseCache.evict(history.getId());
        patientHistoryCache.evict(history.getPatientId());
    }

    /**
     * 진료 기록과 상병의 연결이 틀어진 요청을 감사 이벤트와 스팬에 같은 코드로 남긴다.
     * 예외와 응답은 호출한 자리에서 기존대로 던진다 - GlobalExceptionHandler 는 이벤트를 다시 남기지 않는다.
     */
    private static void denyLink(String action, String reasonCode) {
        AuditEvents.linkDenied(action, reasonCode);
        BusinessSpan.failure(reasonCode);
    }

    // 캐시에 들어가는 값과 쓰기 응답이 같은 모양이어야 하므로 매핑은 한 곳에만 둔다.
    private HistoryDiseaseDTO toDto(HistoryDisease entity) {
        return HistoryDiseaseCache.toDto(entity);
    }

    private String formatDiseasesForHistory(List<HistoryDisease> diseases) {
        if (diseases == null || diseases.isEmpty()) {
            return "";
        }
        return diseases.stream()
                .map(disease -> {
                    String code = disease.getCode() != null ? disease.getCode().trim() : "";
                    String name = disease.getName() != null ? disease.getName().trim() : "";
                    if (code.isBlank()) {
                        return name;
                    }
                    if (name.isBlank()) {
                        return code;
                    }
                    return code + " " + name;
                })
                .filter(value -> value != null && !value.isBlank())
                .collect(Collectors.joining(", "));
    }
}