package com.example.bitcomputer.cache;

import com.example.bitcomputer.model.DeptDTO;
import com.example.bitcomputer.model.DiagnoseDTO;
import com.example.bitcomputer.model.DiseaseDTO;
import com.example.bitcomputer.model.HistoryDTO;
import com.example.bitcomputer.model.HistoryDiagnoseDTO;
import com.example.bitcomputer.model.HistoryDiseaseDTO;
import com.example.bitcomputer.model.PaginatedResponse;
import com.example.bitcomputer.model.PatientDTO;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.serializer.GenericJackson2JsonRedisSerializer;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 이 레포 DTO·엔티티에는 Serializable 이 하나도 없다. GenericJackson2JsonRedisSerializer 의
 * 기본(무인자) 생성자를 쓰면 LocalDate/LocalDateTime 에서 실패하고, 커스텀 ObjectMapper 에
 * 다형 타입 정보(default typing)를 켜지 않으면 Redis 에서 다시 읽어올 때 원래 DTO 타입이
 * 아니라 LinkedHashMap 으로 돌아와 캐시 적중이 ClassCastException 으로 깨진다.
 *
 * <p>환자·진료 캐시가 들어오면서 날짜 필드가 실제로 생겼다 - PatientDTO.birth(LocalDate),
 * HistoryDTO.entryDate(LocalDate) 와 startDate/endDate(java.util.Date). 둘은 Jackson 에서
 * 취급이 다르다(LocalDate 는 JavaTimeModule, java.util.Date 는 non-final 이라 타입 정보가
 * 붙는다). 캐시에 실제로 들어가는 모양 그대로 왕복시켜 고정한다.
 */
class CacheObjectMapperSerializationTest {

    private final GenericJackson2JsonRedisSerializer serializer =
            new GenericJackson2JsonRedisSerializer(CacheObjectMapper.build());

    @Test
    void diagnoseDtoRoundTripsWithExactType() {
        DiagnoseDTO dto = new DiagnoseDTO();
        dto.setId(1);
        dto.setCode("A01");
        dto.setName("감기");
        dto.setDose(2);
        dto.setTime(3);
        dto.setDays(5);

        byte[] json = serializer.serialize(dto);
        Object roundTripped = serializer.deserialize(json);

        assertThat(roundTripped).isInstanceOf(DiagnoseDTO.class);
        assertThat(roundTripped).usingRecursiveComparison().isEqualTo(dto);
    }

    @Test
    void diseaseDtoRoundTripsWithExactType() {
        DiseaseDTO dto = new DiseaseDTO();
        dto.setId(2);
        dto.setCode("J00");
        dto.setName("급성비인두염");
        dto.setNameEn("Common cold");

        byte[] json = serializer.serialize(dto);
        Object roundTripped = serializer.deserialize(json);

        assertThat(roundTripped).isInstanceOf(DiseaseDTO.class);
        assertThat(roundTripped).usingRecursiveComparison().isEqualTo(dto);
    }

    @Test
    void deptDtoRoundTripsWithExactType() {
        DeptDTO dto = new DeptDTO(1, "내과", 7L);

        byte[] json = serializer.serialize(dto);
        Object roundTripped = serializer.deserialize(json);

        assertThat(roundTripped).isInstanceOf(DeptDTO.class);
        assertThat(roundTripped).usingRecursiveComparison().isEqualTo(dto);
    }

    @Test
    void paginatedResponseOfDiagnoseDtoRoundTripsWithExactType() {
        DiagnoseDTO item = new DiagnoseDTO();
        item.setId(1);
        item.setCode("A01");
        item.setName("감기");
        PaginatedResponse<DiagnoseDTO> response = new PaginatedResponse<>(List.of(item), 1L, 0, 50);

        byte[] json = serializer.serialize(response);
        Object roundTripped = serializer.deserialize(json);

        assertThat(roundTripped).isInstanceOf(PaginatedResponse.class);
        assertThat(roundTripped).usingRecursiveComparison().isEqualTo(response);
        @SuppressWarnings("unchecked")
        PaginatedResponse<DiagnoseDTO> typed = (PaginatedResponse<DiagnoseDTO>) roundTripped;
        assertThat(typed.getItems().get(0)).isInstanceOf(DiagnoseDTO.class);
    }

    @Test
    void patientDtoWithLocalDateRoundTripsWithExactType() {
        PatientDTO dto = patient(1, "홍길동");

        Object roundTripped = serializer.deserialize(serializer.serialize(dto));

        assertThat(roundTripped).isInstanceOf(PatientDTO.class);
        assertThat(roundTripped).usingRecursiveComparison().isEqualTo(dto);
        assertThat(((PatientDTO) roundTripped).getBirth()).isEqualTo(LocalDate.of(1990, 1, 2));
    }

    @Test
    void patientListRoundTripsWithExactElementType() {
        // getAllPatients() 가 캐시에 넣는 모양. 리스트 자체가 LinkedHashMap 목록으로
        // 돌아오면 WaitingStatus·진단서 화면이 캐시 적중마다 ClassCastException 으로 죽는다.
        List<PatientDTO> patients = new ArrayList<>(List.of(patient(1, "홍길동"), patient(2, "김철수")));

        Object roundTripped = serializer.deserialize(serializer.serialize(patients));

        assertThat(roundTripped).isInstanceOf(List.class);
        assertThat((List<?>) roundTripped).hasSize(2).allSatisfy(item ->
                assertThat(item).isInstanceOf(PatientDTO.class));
        assertThat(roundTripped).usingRecursiveComparison().isEqualTo(patients);
    }

    @Test
    void historyDtoWithBothDateTypesRoundTripsWithExactType() {
        // entryDate 는 LocalDate, startDate/endDate 는 java.util.Date 다 - 한 DTO 안에
        // 서로 다른 날짜 타입이 섞여 있다.
        HistoryDTO dto = history(10, 1);
        dto.setStartDate(new Date(1_700_000_000_000L));
        dto.setEndDate(new Date(1_700_086_400_000L));

        Object roundTripped = serializer.deserialize(serializer.serialize(dto));

        assertThat(roundTripped).isInstanceOf(HistoryDTO.class);
        assertThat(roundTripped).usingRecursiveComparison().isEqualTo(dto);
        HistoryDTO typed = (HistoryDTO) roundTripped;
        assertThat(typed.getEntryDate()).isEqualTo(LocalDate.of(2026, 9, 21));
        assertThat(typed.getStartDate()).isInstanceOf(Date.class);
    }

    @Test
    void historyListRoundTripsWithExactElementType() {
        // PatientHistoryCache 가 캐시에 넣는 모양(환자별 전체 목록).
        List<HistoryDTO> histories = new ArrayList<>(List.of(history(10, 1), history(11, 1)));

        Object roundTripped = serializer.deserialize(serializer.serialize(histories));

        assertThat((List<?>) roundTripped).hasSize(2).allSatisfy(item ->
                assertThat(item).isInstanceOf(HistoryDTO.class));
        assertThat(roundTripped).usingRecursiveComparison().isEqualTo(histories);
    }

    @Test
    void searchHistoryResponsePayloadRoundTrips() {
        // searchHistory 가 돌려주는 Map<String, Object>. 지금은 이 Map 자체를 캐시하지
        // 않고 안의 목록만 캐시하지만(기간을 키에서 빼려고), 응답 모양이 직렬화 가능한지는
        // 같이 고정해 둔다 - 나중에 이 페이로드를 그대로 캐시하려 할 때 조용히 깨지지 않게.
        Map<String, Object> payload = new HashMap<>();
        payload.put("patientId", 1);
        payload.put("histories", new ArrayList<>(List.of(history(10, 1))));

        Object roundTripped = serializer.deserialize(serializer.serialize(payload));

        assertThat(roundTripped).isInstanceOf(Map.class);
        @SuppressWarnings("unchecked")
        Map<String, Object> typed = (Map<String, Object>) roundTripped;
        assertThat(typed.get("patientId")).isEqualTo(1);
        assertThat((List<?>) typed.get("histories")).singleElement().isInstanceOf(HistoryDTO.class);
        assertThat(roundTripped).usingRecursiveComparison().isEqualTo(payload);
    }

    @Test
    void historyDiseaseListRoundTripsWithExactElementType() {
        HistoryDiseaseDTO dto = new HistoryDiseaseDTO();
        dto.setId(1);
        dto.setHistoryId(10);
        dto.setCode("J00");
        dto.setName("급성비인두염");
        dto.setDegree("주상병");
        List<HistoryDiseaseDTO> diseases = new ArrayList<>(List.of(dto));

        Object roundTripped = serializer.deserialize(serializer.serialize(diseases));

        assertThat((List<?>) roundTripped).singleElement().isInstanceOf(HistoryDiseaseDTO.class);
        assertThat(roundTripped).usingRecursiveComparison().isEqualTo(diseases);
    }

    @Test
    void historyDiagnoseListRoundTripsWithExactElementType() {
        HistoryDiagnoseDTO dto = new HistoryDiagnoseDTO();
        dto.setId(1);
        dto.setHistoryId(10);
        dto.setCode("A01");
        dto.setName("감기약");
        dto.setDose(2);
        dto.setTime(3);
        dto.setDays(5);
        List<HistoryDiagnoseDTO> diagnoses = new ArrayList<>(List.of(dto));

        Object roundTripped = serializer.deserialize(serializer.serialize(diagnoses));

        assertThat((List<?>) roundTripped).singleElement().isInstanceOf(HistoryDiagnoseDTO.class);
        assertThat(roundTripped).usingRecursiveComparison().isEqualTo(diagnoses);
    }

    private static PatientDTO patient(int id, String name) {
        PatientDTO dto = new PatientDTO();
        dto.setId(id);
        dto.setName(name);
        dto.setPhoneNumber("010-0000-0000");
        dto.setIdentityNumber("900102-1234567");
        dto.setVisitNumber("V" + id);
        dto.setBirth(LocalDate.of(1990, 1, 2));
        dto.setGender("M");
        return dto;
    }

    private static HistoryDTO history(int id, int patientId) {
        HistoryDTO dto = new HistoryDTO();
        dto.setId(id);
        dto.setEmployeeId(7);
        dto.setPatientId(patientId);
        dto.setDeptId(1);
        dto.setSymptomDetail("J00 급성비인두염");
        dto.setMemo("메모");
        dto.setEntryDate(LocalDate.of(2026, 9, 21));
        return dto;
    }
}
