package com.example.bitcomputer.cache;

import com.example.bitcomputer.Repository.HistoryDiseaseRepository;
import com.example.bitcomputer.entity.HistoryDisease;
import com.example.bitcomputer.model.HistoryDiseaseDTO;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.stream.Collectors;

/**
 * 진료 기록 하나에 달린 상병 목록 캐시 - <b>데이터 로드만</b> 한다.
 *
 * <p>HistoryDiseaseServiceImpl.getDiseasesForHistory 에 그대로 @Cacheable 을 걸면 안 된다.
 * 그 메서드 안에는 소유자 검사({@code history.getEmployeeId() != employeeId})와 거부 감사
 * 이벤트({@code AuditEvents.linkDenied})가 같이 들어 있어서, 캐시가 적중하는 순간 권한
 * 검사와 감사가 통째로 건너뛰어진다 - 남의 진료 기록이 200 으로 나가고 감사 로그에는
 * 아무것도 남지 않는다. 검사는 서비스에 남기고 로드만 여기로 뺀다.
 *
 * <p>같은 이유로 <b>반드시 별도 빈</b>이어야 한다. 같은 클래스 안에서 부르면 프록시를
 * 타지 않아 @Cacheable 이 조용히 무시된다.
 *
 * <p>키는 historyId 하나면 충분하다 - 소유자 검사가 캐시 밖에 있으므로 employeeId 는
 * 결과를 바꾸지 않는다. employeeId 를 키에 넣으면 같은 데이터가 직원 수만큼 복제될 뿐이다.
 */
@Component
public class HistoryDiseaseCache {

    private final HistoryDiseaseRepository historyDiseaseRepository;

    public HistoryDiseaseCache(HistoryDiseaseRepository historyDiseaseRepository) {
        this.historyDiseaseRepository = historyDiseaseRepository;
    }

    @Cacheable(cacheNames = CacheNames.HISTORY_DISEASES,
            key = "T(com.example.bitcomputer.cache.CacheKeys).id(#historyId)")
    public List<HistoryDiseaseDTO> findByHistoryId(int historyId) {
        return historyDiseaseRepository.findByHistoryId(historyId).stream()
                .map(HistoryDiseaseCache::toDto)
                .collect(Collectors.toList());
    }

    /** @CacheEvict 로 두어야 Redis 장애 때 CacheErrorHandler 가 예외를 삼킨다. */
    @CacheEvict(cacheNames = CacheNames.HISTORY_DISEASES,
            key = "T(com.example.bitcomputer.cache.CacheKeys).id(#historyId)")
    public void evict(int historyId) {
        // @CacheEvict 만이 이 메서드의 일이다.
    }

    public static HistoryDiseaseDTO toDto(HistoryDisease entity) {
        HistoryDiseaseDTO dto = new HistoryDiseaseDTO();
        dto.setId(entity.getId());
        dto.setHistoryId(entity.getHistoryId());
        dto.setDegree(entity.getDegree());
        dto.setCode(entity.getCode());
        dto.setName(entity.getName());
        return dto;
    }
}
