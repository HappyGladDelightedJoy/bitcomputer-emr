package com.example.bitcomputer.cache;

import com.example.bitcomputer.Repository.HistoryDiagnoseRepository;
import com.example.bitcomputer.entity.HistoryDiagnose;
import com.example.bitcomputer.model.HistoryDiagnoseDTO;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.stream.Collectors;

/**
 * 진료 기록 하나에 달린 처방 목록 캐시 - <b>데이터 로드만</b> 한다.
 * 별도 빈으로 두는 이유와 키를 historyId 로만 잡는 이유는 {@link HistoryDiseaseCache} 와 같다:
 * 소유자 검사와 {@code AuditEvents.linkDenied} 를 캐시 밖에 남기기 위해서다.
 */
@Component
public class HistoryDiagnoseCache {

    private final HistoryDiagnoseRepository historyDiagnoseRepository;

    public HistoryDiagnoseCache(HistoryDiagnoseRepository historyDiagnoseRepository) {
        this.historyDiagnoseRepository = historyDiagnoseRepository;
    }

    @Cacheable(cacheNames = CacheNames.HISTORY_DIAGNOSES,
            key = "T(com.example.bitcomputer.cache.CacheKeys).id(#historyId)")
    public List<HistoryDiagnoseDTO> findByHistoryId(int historyId) {
        return historyDiagnoseRepository.findByHistoryId(historyId).stream()
                .map(HistoryDiagnoseCache::toDto)
                .collect(Collectors.toList());
    }

    /** @CacheEvict 로 두어야 Redis 장애 때 CacheErrorHandler 가 예외를 삼킨다. */
    @CacheEvict(cacheNames = CacheNames.HISTORY_DIAGNOSES,
            key = "T(com.example.bitcomputer.cache.CacheKeys).id(#historyId)")
    public void evict(int historyId) {
        // @CacheEvict 만이 이 메서드의 일이다.
    }

    public static HistoryDiagnoseDTO toDto(HistoryDiagnose entity) {
        HistoryDiagnoseDTO dto = new HistoryDiagnoseDTO();
        dto.setId(entity.getId());
        dto.setHistoryId(entity.getHistoryId());
        dto.setCode(entity.getCode());
        dto.setName(entity.getName());
        dto.setDose(entity.getDose());
        dto.setTime(entity.getTime());
        dto.setDays(entity.getDays());
        return dto;
    }
}
