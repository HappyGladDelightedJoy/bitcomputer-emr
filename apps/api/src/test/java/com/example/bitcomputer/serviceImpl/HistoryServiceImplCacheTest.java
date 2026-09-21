package com.example.bitcomputer.serviceImpl;

import com.example.bitcomputer.Repository.HistoryRepository;
import com.example.bitcomputer.Repository.PatientRepository;
import com.example.bitcomputer.cache.PatientHistoryCache;
import com.example.bitcomputer.config.CacheConfig;
import com.example.bitcomputer.config.CacheErrorHandlingConfig;
import com.example.bitcomputer.entity.History;
import com.example.bitcomputer.entity.Patient;
import com.example.bitcomputer.model.HistoryDTO;
import com.example.bitcomputer.model.WriteHistoryDTO;
import com.example.bitcomputer.service.HistoryService;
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

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 진료 기록 목록 캐시(historyList)와 그 무효화.
 *
 * <p>가장 중요한 축은 <b>기간이 키에 들어가지 않는다</b>는 것이다. 프론트가 보내는 기간은
 * 제각각이다 - History.tsx 는 사용자가 고른 1/3/6/12개월, Calender.tsx·TimeLine.tsx 는
 * {@code new Date()} 로 매 렌더 계산한 오늘-5년~오늘. 기간이 키에 들어가면 같은 환자를
 * 보는 화면 셋이 서로 다른 캐시 항목을 쓰고, 쓰기 때 지울 키를 열거할 수 없다.
 */
@ExtendWith(SpringExtension.class)
@ContextConfiguration(classes = {
        CacheConfig.class, CacheErrorHandlingConfig.class,
        PatientHistoryCache.class, HistoryServiceImpl.class})
@ImportAutoConfiguration(CacheAutoConfiguration.class)
@TestPropertySource(properties = "spring.cache.type=simple")
class HistoryServiceImplCacheTest {

    private static final int PATIENT_ID = 1;
    private static final int OTHER_PATIENT_ID = 2;

    @Autowired
    private HistoryService historyService;

    @MockitoBean
    private HistoryRepository historyRepository;

    @MockitoBean
    private PatientRepository patientRepository;

    @Autowired
    private CacheManager cacheManager;

    @BeforeEach
    void clearCaches() {
        cacheManager.getCacheNames()
                .forEach(name -> Objects.requireNonNull(cacheManager.getCache(name)).clear());
        when(patientRepository.findById(PATIENT_ID)).thenReturn(Optional.of(patient(PATIENT_ID)));
        when(patientRepository.findById(OTHER_PATIENT_ID)).thenReturn(Optional.of(patient(OTHER_PATIENT_ID)));
    }

    @Test
    void differentDateRangesForTheSamePatientShareOneCacheEntry() {
        // History.tsx 의 1개월/12개월과 TimeLine.tsx 의 5년 창이 모두 같은 키를 쓴다.
        // 기간(하물며 시각)이 키에 들어가면 매 요청이 새 키가 되어 적중률이 0 이 된다.
        stubAllHistories(history(10, PATIENT_ID, LocalDateTime.of(2026, 9, 21, 9, 30)));

        LocalDate today = LocalDate.of(2026, 9, 21);
        historyService.searchHistory(PATIENT_ID, today.minusMonths(1), today);
        historyService.searchHistory(PATIENT_ID, today.minusMonths(12), today);
        historyService.searchHistory(PATIENT_ID, today.minusYears(5), today);
        historyService.searchHistory(PATIENT_ID, null, null);

        verifyAllHistoriesLoadedOnce();
    }

    @Test
    void differentPatientsDoNotShareACacheEntry() {
        stubAllHistories(PATIENT_ID, history(10, PATIENT_ID, LocalDateTime.of(2026, 9, 21, 9, 30)));
        stubAllHistories(OTHER_PATIENT_ID, history(20, OTHER_PATIENT_ID, LocalDateTime.of(2026, 9, 21, 9, 30)));

        assertThat(historyIds(historyService.searchHistory(PATIENT_ID, null, null))).containsExactly(10);
        assertThat(historyIds(historyService.searchHistory(OTHER_PATIENT_ID, null, null))).containsExactly(20);
    }

    @Test
    void appSideFilteringMatchesTheDatabaseRangeIncludingBothBoundaries() {
        // DB 조건은 entryDate >= start.atStartOfDay() 와 entryDate <= end.atTime(MAX) 라
        // 양끝 날짜를 모두 포함한다. 일 단위로 정규화해 앱에서 걸러도 같은 결과여야 한다 -
        // 경계일 기록이 사라지면 "어제 진료가 안 보인다" 가 된다.
        stubAllHistories(
                history(1, PATIENT_ID, LocalDateTime.of(2026, 9, 20, 23, 59, 59)),
                history(2, PATIENT_ID, LocalDateTime.of(2026, 9, 10, 0, 0)),
                history(3, PATIENT_ID, LocalDateTime.of(2026, 9, 1, 12, 0)),
                history(4, PATIENT_ID, LocalDateTime.of(2026, 8, 31, 23, 59)));

        Map<String, Object> result = historyService.searchHistory(
                PATIENT_ID, LocalDate.of(2026, 9, 1), LocalDate.of(2026, 9, 20));

        // 시작일 당일(3번, 12:00)과 종료일 당일 늦은 시각(1번, 23:59:59)이 모두 들어오고
        // 범위 밖(4번)만 빠진다.
        assertThat(historyIds(result)).containsExactly(1, 2, 3);
        assertThat(result.get("patientId")).isEqualTo(PATIENT_ID);
    }

    @Test
    void openEndedRangesBehaveLikeTheNullParameters() {
        stubAllHistories(
                history(1, PATIENT_ID, LocalDateTime.of(2026, 9, 20, 10, 0)),
                history(2, PATIENT_ID, LocalDateTime.of(2026, 9, 1, 10, 0)));

        assertThat(historyIds(historyService.searchHistory(PATIENT_ID, LocalDate.of(2026, 9, 10), null)))
                .containsExactly(1);
        assertThat(historyIds(historyService.searchHistory(PATIENT_ID, null, LocalDate.of(2026, 9, 10))))
                .containsExactly(2);
        assertThat(historyIds(historyService.searchHistory(PATIENT_ID, null, null)))
                .containsExactly(1, 2);
    }

    @Test
    void cachedListKeepsTheDatabaseOrdering() {
        // DB 는 entryDate DESC 로 준다. 앱 필터는 순서를 건드리지 않아야 한다.
        stubAllHistories(
                history(1, PATIENT_ID, LocalDateTime.of(2026, 9, 20, 10, 0)),
                history(2, PATIENT_ID, LocalDateTime.of(2026, 9, 10, 10, 0)),
                history(3, PATIENT_ID, LocalDateTime.of(2026, 9, 1, 10, 0)));

        assertThat(historyIds(historyService.searchHistory(PATIENT_ID, null, null))).containsExactly(1, 2, 3);
    }

    @Test
    void writeHistoryEvictsThatPatientsList() {
        stubAllHistories(history(10, PATIENT_ID, LocalDateTime.of(2026, 9, 1, 10, 0)));
        historyService.searchHistory(PATIENT_ID, null, null);
        verifyAllHistoriesLoadedOnce();

        when(historyRepository.save(any(History.class)))
                .thenReturn(history(11, PATIENT_ID, LocalDateTime.of(2026, 9, 21, 10, 0)));
        stubAllHistories(
                history(11, PATIENT_ID, LocalDateTime.of(2026, 9, 21, 10, 0)),
                history(10, PATIENT_ID, LocalDateTime.of(2026, 9, 1, 10, 0)));

        historyService.writeHistory(writeRequest(PATIENT_ID));

        assertThat(historyIds(historyService.searchHistory(PATIENT_ID, null, null))).containsExactly(11, 10);
    }

    @Test
    void writeHistoryFromTheWriteDtoPathAlsoEvicts() {
        stubAllHistories(history(10, PATIENT_ID, LocalDateTime.of(2026, 9, 1, 10, 0)));
        historyService.searchHistory(PATIENT_ID, null, null);

        when(historyRepository.save(any(History.class)))
                .thenReturn(history(12, PATIENT_ID, LocalDateTime.of(2026, 9, 21, 10, 0)));
        stubAllHistories(
                history(12, PATIENT_ID, LocalDateTime.of(2026, 9, 21, 10, 0)),
                history(10, PATIENT_ID, LocalDateTime.of(2026, 9, 1, 10, 0)));

        WriteHistoryDTO request = new WriteHistoryDTO();
        request.setEmployeeId(7);
        request.setPatientId(PATIENT_ID);
        request.setDeptId(1);
        request.setEntryDate(LocalDate.of(2026, 9, 21));
        historyService.writeHistory(request);

        assertThat(historyIds(historyService.searchHistory(PATIENT_ID, null, null))).containsExactly(12, 10);
    }

    @Test
    void updateHistoryEvictsBothTheOldAndTheNewPatient() {
        // updateHistory 는 patientId 자체를 바꿀 수 있다. 옛 환자 목록을 안 지우면
        // 옮겨 간 기록이 TTL 동안 옛 환자 화면에 남는다.
        History stored = history(10, PATIENT_ID, LocalDateTime.of(2026, 9, 1, 10, 0));
        stubAllHistories(PATIENT_ID, history(10, PATIENT_ID, LocalDateTime.of(2026, 9, 1, 10, 0)));
        stubAllHistories(OTHER_PATIENT_ID);

        assertThat(historyIds(historyService.searchHistory(PATIENT_ID, null, null))).containsExactly(10);
        assertThat(historyIds(historyService.searchHistory(OTHER_PATIENT_ID, null, null))).isEmpty();

        when(historyRepository.findById(10)).thenReturn(Optional.of(stored));
        when(historyRepository.save(any(History.class)))
                .thenReturn(history(10, OTHER_PATIENT_ID, LocalDateTime.of(2026, 9, 1, 10, 0)));

        HistoryDTO request = new HistoryDTO();
        request.setPatientId(OTHER_PATIENT_ID);
        historyService.updateHistory(10, request);

        // 옛 환자 목록에서는 빠지고, 새 환자 목록에는 들어와야 한다.
        stubAllHistories(PATIENT_ID);
        stubAllHistories(OTHER_PATIENT_ID, history(10, OTHER_PATIENT_ID, LocalDateTime.of(2026, 9, 1, 10, 0)));

        assertThat(historyIds(historyService.searchHistory(PATIENT_ID, null, null))).isEmpty();
        assertThat(historyIds(historyService.searchHistory(OTHER_PATIENT_ID, null, null))).containsExactly(10);
    }

    @Test
    void updateHistoryFromTheWriteDtoPathAlsoEvictsBothPatients() {
        History stored = history(10, PATIENT_ID, LocalDateTime.of(2026, 9, 1, 10, 0));
        stubAllHistories(PATIENT_ID, history(10, PATIENT_ID, LocalDateTime.of(2026, 9, 1, 10, 0)));
        stubAllHistories(OTHER_PATIENT_ID);

        historyService.searchHistory(PATIENT_ID, null, null);
        historyService.searchHistory(OTHER_PATIENT_ID, null, null);

        when(historyRepository.findById(10)).thenReturn(Optional.of(stored));
        when(historyRepository.save(any(History.class)))
                .thenReturn(history(10, OTHER_PATIENT_ID, LocalDateTime.of(2026, 9, 2, 10, 0)));

        WriteHistoryDTO request = new WriteHistoryDTO();
        request.setEmployeeId(7);
        request.setPatientId(OTHER_PATIENT_ID);
        request.setDeptId(1);
        request.setEntryDate(LocalDate.of(2026, 9, 2));
        historyService.updateHistory(10, request);

        stubAllHistories(PATIENT_ID);
        stubAllHistories(OTHER_PATIENT_ID, history(10, OTHER_PATIENT_ID, LocalDateTime.of(2026, 9, 2, 10, 0)));

        assertThat(historyIds(historyService.searchHistory(PATIENT_ID, null, null))).isEmpty();
        assertThat(historyIds(historyService.searchHistory(OTHER_PATIENT_ID, null, null))).containsExactly(10);
    }

    private void stubAllHistories(History... histories) {
        stubAllHistories(PATIENT_ID, histories);
    }

    /** 캐시는 기간 없는 전체 조회 하나만 쓴다 - 스텁도 그 호출만 잡는다. */
    private void stubAllHistories(int patientId, History... histories) {
        when(historyRepository.searchHistories(eq(patientId), isNull(), isNull()))
                .thenReturn(List.of(histories));
    }

    private void verifyAllHistoriesLoadedOnce() {
        verify(historyRepository, times(1)).searchHistories(eq(PATIENT_ID), isNull(), isNull());
    }

    @SuppressWarnings("unchecked")
    private static List<Integer> historyIds(Map<String, Object> result) {
        return ((List<HistoryDTO>) result.get("histories")).stream().map(HistoryDTO::getId).toList();
    }

    private static History history(int id, int patientId, LocalDateTime entryDate) {
        History history = new History();
        history.setId(id);
        history.setEmployeeId(7);
        history.setPatientId(patientId);
        history.setDeptId(1);
        history.setEntryDate(entryDate);
        return history;
    }

    private static Patient patient(int id) {
        Patient patient = new Patient();
        patient.setId(id);
        patient.setName("환자" + id);
        return patient;
    }

    private static HistoryDTO writeRequest(int patientId) {
        HistoryDTO dto = new HistoryDTO();
        dto.setEmployeeId(7);
        dto.setPatientId(patientId);
        dto.setDeptId(1);
        dto.setEntryDate(LocalDate.of(2026, 9, 21));
        return dto;
    }
}
