package com.example.bitcomputer.serviceImpl;

import com.example.bitcomputer.Repository.HistoryDiagnoseRepository;
import com.example.bitcomputer.Repository.HistoryRepository;
import com.example.bitcomputer.Repository.DiagnoseRepository;
import com.example.bitcomputer.cache.HistoryDiagnoseCache;
import com.example.bitcomputer.cache.PatientHistoryCache;
import com.example.bitcomputer.entity.Diagnose;
import com.example.bitcomputer.entity.History;
import com.example.bitcomputer.entity.HistoryDiagnose;
import com.example.bitcomputer.model.HistoryDiagnoseDTO;
import com.example.bitcomputer.observability.AuditEvents;
import com.example.bitcomputer.observability.BusinessSpan;
import com.example.bitcomputer.observability.DomainRuleMetrics;
import com.example.bitcomputer.service.HistoryDiagnoseService;
import jakarta.persistence.EntityNotFoundException;
import jakarta.transaction.Transactional;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.List;
import java.util.stream.Collectors;

@Service
public class HistoryDiagnoseServiceImpl implements HistoryDiagnoseService {

    private static final String ACTION_SET = "HISTORY_DIAGNOSES_SET";
    private static final String ACTION_ADD = "HISTORY_DIAGNOSE_ADD";
    private static final String ACTION_VIEW = "HISTORY_DIAGNOSES_VIEW";

    private final HistoryDiagnoseRepository historyDiagnoseRepository;
    private final HistoryRepository historyRepository;
    private final DiagnoseRepository diagnoseRepository;
    private final HistoryDiagnoseCache historyDiagnoseCache;
    private final PatientHistoryCache patientHistoryCache;

    public HistoryDiagnoseServiceImpl(
            HistoryDiagnoseRepository historyDiagnoseRepository,
            HistoryRepository historyRepository,
            DiagnoseRepository diagnoseRepository,
            HistoryDiagnoseCache historyDiagnoseCache,
            PatientHistoryCache patientHistoryCache) {
        this.historyDiagnoseRepository = historyDiagnoseRepository;
        this.historyRepository = historyRepository;
        this.diagnoseRepository = diagnoseRepository;
        this.historyDiagnoseCache = historyDiagnoseCache;
        this.patientHistoryCache = patientHistoryCache;
    }

    @Override
    @Transactional
    public List<HistoryDiagnoseDTO> setDiagnosesForHistory(int employeeId, int historyId, List<HistoryDiagnoseDTO> diagnoses) {
        BusinessSpan.operation("treatment.prescriptions_set");
        History history = historyRepository.findById(historyId)
                .orElseThrow(() -> {
                    denyLink(ACTION_SET, "HISTORY_NOT_FOUND");
                    return new EntityNotFoundException("History not found with id " + historyId);
                });

        if (history.getEmployeeId() != employeeId) {
            denyLink(ACTION_SET, "EMPLOYEE_NOT_HISTORY_OWNER");
            throw new org.springframework.security.access.AccessDeniedException("Forbidden");
        }

        historyDiagnoseRepository.deleteByHistoryId(history.getId());

        List<HistoryDiagnose> toSave = diagnoses.stream()
                .map(dto -> {
                    HistoryDiagnose entity = new HistoryDiagnose();
                    entity.setHistoryId(history.getId());

                    int diagnoseId = dto.getId();
                    if (diagnoseId <= 0) {
                        throw new IllegalArgumentException("Diagnose id must be valid");
                    }

                    Diagnose diagnose = diagnoseRepository.findById(diagnoseId)
                            .orElseThrow(() -> {
                                denyLink(ACTION_SET, "DIAGNOSE_NOT_FOUND");
                                return new EntityNotFoundException("Diagnose not found with id " + diagnoseId);
                            });

                    entity.setCode(diagnose.getCode());
                    entity.setName(diagnose.getName());
                    entity.setDose(diagnose.getDose());
                    entity.setTime(diagnose.getTime());
                    entity.setDays(diagnose.getDays());

                    return entity;
                })
                .collect(Collectors.toList());

        List<HistoryDiagnose> saved = historyDiagnoseRepository.saveAll(toSave);
        history.setEntryDate(LocalDateTime.now());
        historyRepository.save(history);
        evictAfterWrite(history);
        BusinessSpan.itemCount(saved.size());
        BusinessSpan.success();
        return saved.stream().map(this::toDto).collect(Collectors.toList());
    }

    @Override
    @Transactional
    public HistoryDiagnoseDTO addDiagnoseById(int employeeId, int historyId, int diagnoseId) {
        BusinessSpan.operation("treatment.prescription_add");
        History history = historyRepository.findById(historyId)
                .orElseThrow(() -> {
                    denyLink(ACTION_ADD, "HISTORY_NOT_FOUND");
                    return new EntityNotFoundException("History not found with id " + historyId);
                });

        if (history.getEmployeeId() != employeeId) {
            denyLink(ACTION_ADD, "EMPLOYEE_NOT_HISTORY_OWNER");
            throw new org.springframework.security.access.AccessDeniedException("Forbidden");
        }

        Diagnose diagnose = diagnoseRepository.findById(diagnoseId)
                .orElseThrow(() -> {
                    denyLink(ACTION_ADD, "DIAGNOSE_NOT_FOUND");
                    return new EntityNotFoundException("Diagnose not found with id " + diagnoseId);
                });

        List<HistoryDiagnose> existing = historyDiagnoseRepository.findByHistoryId(historyId);
        boolean alreadyExists = existing.stream()
                .anyMatch(hd -> hd.getCode().equals(diagnose.getCode()));

        if (alreadyExists) {
            DomainRuleMetrics.rejected("history_diagnose", "duplicate_code");
            throw new IllegalArgumentException("Diagnose already exists for this history");
        }

        HistoryDiagnose entity = new HistoryDiagnose();
        entity.setHistoryId(history.getId());
        entity.setCode(diagnose.getCode());
        entity.setName(diagnose.getName());
        entity.setDose(diagnose.getDose());
        entity.setTime(diagnose.getTime());
        entity.setDays(diagnose.getDays());

        HistoryDiagnose saved = historyDiagnoseRepository.save(entity);
        history.setEntryDate(LocalDateTime.now());
        historyRepository.save(history);
        evictAfterWrite(history);
        BusinessSpan.success();
        return toDto(saved);
    }

    @Override
    @Transactional
    public List<HistoryDiagnoseDTO> getDiagnosesForHistory(int employeeId, int historyId) {
        BusinessSpan.operation("treatment.prescriptions_view");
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
        List<HistoryDiagnoseDTO> result = historyDiagnoseCache.findByHistoryId(historyId);
        BusinessSpan.success();
        return result;
    }

    /**
     * 처방을 바꾸면 두 캐시가 스테일이 된다.
     * <ol>
     *   <li>그 진료 기록의 처방 목록.</li>
     *   <li>그 <b>환자</b>의 진료 기록 목록 - 이 메서드들이 {@code history.entryDate} 를
     *       지금 시각으로 갱신하므로 HistoryDTO 내용(과 DB 정렬 순서)이 달라진다.</li>
     * </ol>
     * 둘 다 @CacheEvict 가 붙은 별도 빈을 거치므로, Redis 가 죽어도 CacheErrorHandler 가
     * 예외를 삼키고 emr.cache.error 를 올린다 - 이미 커밋된 쓰기가 500 으로 나가지 않는다.
     */
    private void evictAfterWrite(History history) {
        historyDiagnoseCache.evict(history.getId());
        patientHistoryCache.evict(history.getPatientId());
    }

    /**
     * 진료 기록과 처방의 연결이 틀어진 요청을 감사 이벤트와 스팬에 같은 코드로 남긴다.
     * 예외와 응답은 호출한 자리에서 기존대로 던진다 - GlobalExceptionHandler 는 이벤트를 다시 남기지 않는다.
     */
    private static void denyLink(String action, String reasonCode) {
        AuditEvents.linkDenied(action, reasonCode);
        BusinessSpan.failure(reasonCode);
    }

    // 캐시에 들어가는 값과 쓰기 응답이 같은 모양이어야 하므로 매핑은 한 곳에만 둔다.
    private HistoryDiagnoseDTO toDto(HistoryDiagnose entity) {
        return HistoryDiagnoseCache.toDto(entity);
    }
}

