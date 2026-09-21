package com.example.bitcomputer.serviceImpl;

import ch.qos.logback.classic.spi.ILoggingEvent;
import com.example.bitcomputer.Repository.DiagnoseRepository;
import com.example.bitcomputer.Repository.DiseaseRepository;
import com.example.bitcomputer.Repository.HistoryDiagnoseRepository;
import com.example.bitcomputer.Repository.HistoryDiseaseRepository;
import com.example.bitcomputer.Repository.HistoryRepository;
import com.example.bitcomputer.cache.CacheNames;
import com.example.bitcomputer.cache.HistoryDiagnoseCache;
import com.example.bitcomputer.cache.HistoryDiseaseCache;
import com.example.bitcomputer.cache.PatientHistoryCache;
import com.example.bitcomputer.config.CacheConfig;
import com.example.bitcomputer.config.CacheErrorHandlingConfig;
import com.example.bitcomputer.entity.Diagnose;
import com.example.bitcomputer.entity.Disease;
import com.example.bitcomputer.entity.History;
import com.example.bitcomputer.entity.HistoryDiagnose;
import com.example.bitcomputer.entity.HistoryDisease;
import com.example.bitcomputer.model.HistoryDiagnoseDTO;
import com.example.bitcomputer.model.HistoryDiseaseDTO;
import com.example.bitcomputer.observability.AuditEventCapture;
import com.example.bitcomputer.service.HistoryDiagnoseService;
import com.example.bitcomputer.service.HistoryDiseaseService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.cache.CacheAutoConfiguration;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.junit.jupiter.SpringExtension;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

import static com.example.bitcomputer.observability.AuditEventCapture.kv;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 진료 기록 하나에 달린 상병·처방 목록 캐시와, 그 캐시가 권한 검사를 건너뛰지 않는지.
 *
 * <p>이 클래스의 핵심은 {@link #cachedDiseasesStillDenyANonOwner()} 와 그 처방 짝이다.
 * {@code getDiseasesForHistory}/{@code getDiagnosesForHistory} 에 @Cacheable 을 그대로
 * 걸면 안 된다 - 메서드 안에 소유자 검사와 {@code AuditEvents.linkDenied} 가 들어 있어서,
 * 캐시가 적중하는 순간 둘 다 통째로 건너뛰어진다. 남의 진료 기록이 200 으로 나가고 감사
 * 로그에는 아무것도 남지 않는다. 그래서 로드만 별도 빈으로 뺐고, 이 테스트는 캐시가
 * <b>채워진 뒤에도</b> 비소유자 요청이 막히는지를 고정한다.
 */
@ExtendWith(SpringExtension.class)
@ContextConfiguration(classes = {
        CacheConfig.class, CacheErrorHandlingConfig.class,
        PatientHistoryCache.class, HistoryDiseaseCache.class, HistoryDiagnoseCache.class,
        HistoryDiseaseServiceImpl.class, HistoryDiagnoseServiceImpl.class})
@ImportAutoConfiguration(CacheAutoConfiguration.class)
@TestPropertySource(properties = "spring.cache.type=simple")
class HistoryLinkCacheTest {

    private static final int HISTORY_ID = 11;
    private static final int PATIENT_ID = 3;
    private static final int OWNER = 7;
    private static final int OTHER_EMPLOYEE = 8;

    @Autowired
    private HistoryDiseaseService historyDiseaseService;

    @Autowired
    private HistoryDiagnoseService historyDiagnoseService;

    @MockitoBean
    private HistoryRepository historyRepository;

    @MockitoBean
    private HistoryDiseaseRepository historyDiseaseRepository;

    @MockitoBean
    private HistoryDiagnoseRepository historyDiagnoseRepository;

    @MockitoBean
    private DiseaseRepository diseaseRepository;

    @MockitoBean
    private DiagnoseRepository diagnoseRepository;

    @Autowired
    private CacheManager cacheManager;

    private AuditEventCapture capture;

    @BeforeEach
    void setUp() {
        cacheManager.getCacheNames()
                .forEach(name -> Objects.requireNonNull(cacheManager.getCache(name)).clear());
        when(historyRepository.findById(HISTORY_ID)).thenReturn(Optional.of(history()));
        capture = new AuditEventCapture();
    }

    @AfterEach
    void tearDown() {
        capture.close();
    }

    @Test
    void diseasesForOneHistoryAreLoadedFromTheDatabaseOnlyOnce() {
        when(historyDiseaseRepository.findByHistoryId(HISTORY_ID)).thenReturn(List.of(disease(1, "J00")));

        assertThat(historyDiseaseService.getDiseasesForHistory(OWNER, HISTORY_ID)).hasSize(1);
        assertThat(historyDiseaseService.getDiseasesForHistory(OWNER, HISTORY_ID)).hasSize(1);

        verify(historyDiseaseRepository, times(1)).findByHistoryId(HISTORY_ID);
    }

    @Test
    void diagnosesForOneHistoryAreLoadedFromTheDatabaseOnlyOnce() {
        when(historyDiagnoseRepository.findByHistoryId(HISTORY_ID)).thenReturn(List.of(diagnose(1, "A01")));

        assertThat(historyDiagnoseService.getDiagnosesForHistory(OWNER, HISTORY_ID)).hasSize(1);
        assertThat(historyDiagnoseService.getDiagnosesForHistory(OWNER, HISTORY_ID)).hasSize(1);

        verify(historyDiagnoseRepository, times(1)).findByHistoryId(HISTORY_ID);
    }

    @Test
    void cachedDiseasesStillDenyANonOwner() {
        when(historyDiseaseRepository.findByHistoryId(HISTORY_ID)).thenReturn(List.of(disease(1, "J00")));

        // 소유자가 먼저 읽어 캐시를 채운다.
        assertThat(historyDiseaseService.getDiseasesForHistory(OWNER, HISTORY_ID)).hasSize(1);
        assertThat(cacheOf(CacheNames.HISTORY_DISEASES).get("11")).isNotNull();

        assertThatThrownBy(() -> historyDiseaseService.getDiseasesForHistory(OTHER_EMPLOYEE, HISTORY_ID))
                .isInstanceOf(AccessDeniedException.class)
                .hasMessage("Forbidden");

        assertLinkDenied("HISTORY_DISEASES_VIEW");
        // 캐시 적중 여부와 무관하게 소유자 정보는 매번 DB 에서 읽어야 한다 -
        // 소유자 정보(권한 판정 입력값)는 캐시 대상이 아니다.
        verify(historyRepository, times(2)).findById(HISTORY_ID);
    }

    @Test
    void cachedDiagnosesStillDenyANonOwner() {
        when(historyDiagnoseRepository.findByHistoryId(HISTORY_ID)).thenReturn(List.of(diagnose(1, "A01")));

        assertThat(historyDiagnoseService.getDiagnosesForHistory(OWNER, HISTORY_ID)).hasSize(1);
        assertThat(cacheOf(CacheNames.HISTORY_DIAGNOSES).get("11")).isNotNull();

        assertThatThrownBy(() -> historyDiagnoseService.getDiagnosesForHistory(OTHER_EMPLOYEE, HISTORY_ID))
                .isInstanceOf(AccessDeniedException.class)
                .hasMessage("Forbidden");

        assertLinkDenied("HISTORY_DIAGNOSES_VIEW");
        verify(historyRepository, times(2)).findById(HISTORY_ID);
    }

    @Test
    void settingDiseasesEvictsBothTheLinkListAndThePatientHistoryList() {
        // symptomDetail 을 더티체킹으로 바꾸므로 그 환자의 진료 기록 목록도 스테일이 된다.
        when(historyDiseaseRepository.saveAll(anyList())).thenReturn(List.of(disease(1, "J00")));
        primeCaches();

        HistoryDiseaseDTO request = new HistoryDiseaseDTO();
        request.setCode("J00");
        request.setName("급성비인두염");
        historyDiseaseService.setDiseasesForHistory(OWNER, HISTORY_ID, List.of(request));

        assertThat(cacheOf(CacheNames.HISTORY_DISEASES).get("11")).isNull();
        assertThat(cacheOf(CacheNames.HISTORY_LIST).get("3")).isNull();
    }

    @Test
    void addingADiseaseEvictsBothTheLinkListAndThePatientHistoryList() {
        when(diseaseRepository.findById(5)).thenReturn(Optional.of(diseaseMaster(5, "J00")));
        when(historyDiseaseRepository.findByHistoryId(HISTORY_ID)).thenReturn(List.of());
        when(historyDiseaseRepository.save(any(HistoryDisease.class))).thenReturn(disease(1, "J00"));
        primeCaches();

        historyDiseaseService.addDiseaseById(OWNER, HISTORY_ID, 5, "주상병");

        assertThat(cacheOf(CacheNames.HISTORY_DISEASES).get("11")).isNull();
        assertThat(cacheOf(CacheNames.HISTORY_LIST).get("3")).isNull();
    }

    @Test
    void settingDiagnosesEvictsBothTheLinkListAndThePatientHistoryList() {
        // entryDate 를 지금 시각으로 갱신하므로 그 환자의 진료 기록 목록도 스테일이 된다.
        when(historyDiagnoseRepository.saveAll(anyList())).thenReturn(List.of(diagnose(1, "A01")));
        when(diagnoseRepository.findById(5)).thenReturn(Optional.of(diagnoseMaster(5, "A01")));
        when(historyRepository.save(any(History.class))).thenReturn(history());
        primeCaches();

        HistoryDiagnoseDTO request = new HistoryDiagnoseDTO();
        request.setId(5);
        historyDiagnoseService.setDiagnosesForHistory(OWNER, HISTORY_ID, List.of(request));

        assertThat(cacheOf(CacheNames.HISTORY_DIAGNOSES).get("11")).isNull();
        assertThat(cacheOf(CacheNames.HISTORY_LIST).get("3")).isNull();
    }

    @Test
    void addingADiagnoseEvictsBothTheLinkListAndThePatientHistoryList() {
        when(diagnoseRepository.findById(5)).thenReturn(Optional.of(diagnoseMaster(5, "A01")));
        when(historyDiagnoseRepository.findByHistoryId(HISTORY_ID)).thenReturn(List.of());
        when(historyDiagnoseRepository.save(any(HistoryDiagnose.class))).thenReturn(diagnose(1, "A01"));
        when(historyRepository.save(any(History.class))).thenReturn(history());
        primeCaches();

        historyDiagnoseService.addDiagnoseById(OWNER, HISTORY_ID, 5);

        assertThat(cacheOf(CacheNames.HISTORY_DIAGNOSES).get("11")).isNull();
        assertThat(cacheOf(CacheNames.HISTORY_LIST).get("3")).isNull();
    }

    /** 캐시가 실제로 채워져 있는 상태에서 쓰기를 해야 evict 가 의미 있게 검증된다. */
    private void primeCaches() {
        cacheOf(CacheNames.HISTORY_DISEASES).put("11", List.of());
        cacheOf(CacheNames.HISTORY_DIAGNOSES).put("11", List.of());
        cacheOf(CacheNames.HISTORY_LIST).put("3", List.of());
        assertThat(cacheOf(CacheNames.HISTORY_LIST).get("3")).isNotNull();
    }

    private Cache cacheOf(String name) {
        return Objects.requireNonNull(cacheManager.getCache(name));
    }

    private void assertLinkDenied(String action) {
        List<ILoggingEvent> events = capture.byAction(action);
        assertThat(events).as("링크 검증 거부 감사 이벤트 %s", action).hasSize(1);
        ILoggingEvent event = events.get(0);
        assertThat(kv(event, "event_type")).isEqualTo("link_validation");
        assertThat(kv(event, "outcome")).isEqualTo("DENIED");
        assertThat(kv(event, "reason_code")).isEqualTo("EMPLOYEE_NOT_HISTORY_OWNER");
    }

    private static History history() {
        History history = new History();
        history.setId(HISTORY_ID);
        history.setEmployeeId(OWNER);
        history.setPatientId(PATIENT_ID);
        history.setDeptId(1);
        history.setEntryDate(LocalDateTime.of(2026, 9, 21, 9, 30));
        return history;
    }

    private static HistoryDisease disease(int id, String code) {
        HistoryDisease entity = new HistoryDisease();
        entity.setId(id);
        entity.setHistoryId(HISTORY_ID);
        entity.setCode(code);
        entity.setName("급성비인두염");
        entity.setDegree("주상병");
        return entity;
    }

    private static Disease diseaseMaster(int id, String code) {
        Disease disease = new Disease();
        disease.setId(id);
        disease.setCode(code);
        disease.setName("급성비인두염");
        return disease;
    }

    private static HistoryDiagnose diagnose(int id, String code) {
        HistoryDiagnose entity = new HistoryDiagnose();
        entity.setId(id);
        entity.setHistoryId(HISTORY_ID);
        entity.setCode(code);
        entity.setName("감기약");
        entity.setDose(2);
        entity.setTime(3);
        entity.setDays(5);
        return entity;
    }

    private static Diagnose diagnoseMaster(int id, String code) {
        Diagnose diagnose = new Diagnose();
        diagnose.setId(id);
        diagnose.setCode(code);
        diagnose.setName("감기약");
        diagnose.setDose(2);
        diagnose.setTime(3);
        diagnose.setDays(5);
        return diagnose;
    }
}
