package com.example.bitcomputer.cache;

import com.example.bitcomputer.Repository.HistoryRepository;
import com.example.bitcomputer.entity.History;
import com.example.bitcomputer.model.HistoryDTO;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.stream.Collectors;

/**
 * 환자 한 명의 진료 기록 목록 캐시.
 *
 * <p><b>별도 빈인 이유</b> - HistoryServiceImpl.searchHistory 안에서 같은 클래스의
 * 메서드를 부르면 Spring AOP 프록시를 타지 않아 @Cacheable 이 통째로 무시된다.
 *
 * <p><b>기간을 키에 넣지 않는 이유</b> - 화면이 보내는 기간이 제각각이다. History.tsx 는
 * 사용자가 고르는 1/3/6/12개월을, Calender.tsx·TimeLine.tsx 는 {@code new Date()} 로
 * 매 렌더 계산한 오늘-5년~오늘을 보낸다. 기간이 키에 들어가면 (1) 한 환자를 보는 화면
 * 셋이 각자 다른 캐시 항목을 쓰고, (2) 무엇보다 진료 기록이 바뀌었을 때 지워야 할 키를
 * 열거할 수 없어 단일 키 evict 가 불가능해진다(cache 전체를 비우는 allEntries 만 남는데,
 * 처방 한 줄 추가할 때마다 전 환자의 캐시가 날아간다).
 *
 * <p>그래서 <b>환자별 전체 목록</b>만 캐시하고 기간은 앱에서 거른다. 미스일 때 DB 에서
 * 읽는 행 수는 그 환자의 전체 진료 기록인데, 지금도 Calender·TimeLine 이 오늘-5년 창을
 * 쓰므로 사실상 같은 범위다 - 즉 이 변경으로 늘어나는 행은 5년보다 오래된 기록뿐이고,
 * 대신 같은 환자를 보는 화면 셋이 캐시 항목 하나를 공유하게 된다.
 */
@Component
public class PatientHistoryCache {

    private final HistoryRepository historyRepository;

    public PatientHistoryCache(HistoryRepository historyRepository) {
        this.historyRepository = historyRepository;
    }

    /** 기간 제한 없이 그 환자의 진료 기록 전체. 정렬은 DB 가 준 순서(entryDate DESC)를 그대로 둔다. */
    @Cacheable(cacheNames = CacheNames.HISTORY_LIST,
            key = "T(com.example.bitcomputer.cache.CacheKeys).id(#patientId)")
    public List<HistoryDTO> findAllByPatientId(int patientId) {
        return historyRepository.searchHistories(patientId, null, null).stream()
                .map(PatientHistoryCache::toDto)
                .collect(Collectors.toList());
    }

    /**
     * 그 환자의 목록 캐시를 지운다. @CacheEvict 로 두어야 Redis 가 죽었을 때
     * CacheErrorHandler 가 예외를 삼키고 emr.cache.error 를 올린다 - cacheManager 에서
     * Cache 를 직접 꺼내 evict 하면 그 경로를 타지 않아, 이미 커밋된 쓰기가 500 으로 나간다.
     */
    @CacheEvict(cacheNames = CacheNames.HISTORY_LIST,
            key = "T(com.example.bitcomputer.cache.CacheKeys).id(#patientId)")
    public void evict(int patientId) {
        // @CacheEvict 만이 이 메서드의 일이다.
    }

    /**
     * {@code searchHistories(patientId, start, end)} 의 기간 조건을 앱에서 그대로 재현한다.
     * DTO 의 entryDate 는 이미 일 단위(LocalDate)이고, DB 조건은
     * {@code entryDate >= start.atStartOfDay()} 와 {@code entryDate <= end.atTime(MAX)} 라
     * 양끝 모두 그 날짜를 포함한다 - 그래서 LocalDate 비교와 결과가 같다.
     *
     * <p>경계 밖의 한 가지: SQL 에서 NULL 비교는 참이 되지 않으므로, 기간 조건이 하나라도
     * 걸리면 entryDate 가 NULL 인 행은 빠진다. 기간이 둘 다 없을 때만 전부 통과한다.
     * (entry_date 는 NOT NULL 이라 실제로는 생기지 않지만, 조건을 그대로 옮겨 둔다.)
     */
    public static boolean withinRange(LocalDate entryDate, LocalDate startDate, LocalDate endDate) {
        if (startDate == null && endDate == null) {
            return true;
        }
        if (entryDate == null) {
            return false;
        }
        if (startDate != null && entryDate.isBefore(startDate)) {
            return false;
        }
        return endDate == null || !entryDate.isAfter(endDate);
    }

    public static HistoryDTO toDto(History history) {
        HistoryDTO dto = new HistoryDTO();
        dto.setId(history.getId());
        dto.setEmployeeId(history.getEmployeeId());
        dto.setPatientId(history.getPatientId());
        dto.setDeptId(history.getDeptId());
        dto.setSymptomDetail(history.getSymptomDetail());
        dto.setMemo(history.getMemo());
        dto.setEntryDate(toLocalDate(history.getEntryDate()));
        return dto;
    }

    private static LocalDate toLocalDate(LocalDateTime entryDate) {
        return entryDate == null ? null : entryDate.toLocalDate();
    }
}
