package com.example.bitcomputer.cache;

import com.example.bitcomputer.model.DeptDTO;
import com.example.bitcomputer.model.DiagnoseDTO;
import com.example.bitcomputer.model.DiseaseDTO;
import com.example.bitcomputer.model.PaginatedResponse;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.serializer.GenericJackson2JsonRedisSerializer;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 이 레포 DTO·엔티티에는 Serializable 이 하나도 없다. GenericJackson2JsonRedisSerializer 의
 * 기본(무인자) 생성자를 쓰면 LocalDate/LocalDateTime 에서 실패하고, 커스텀 ObjectMapper 에
 * 다형 타입 정보(default typing)를 켜지 않으면 Redis 에서 다시 읽어올 때 원래 DTO 타입이
 * 아니라 LinkedHashMap 으로 돌아와 캐시 적중이 ClassCastException 으로 깨진다.
 *
 * 이번 PR 대상 DTO 에는 날짜 필드가 없지만, 기본 ObjectMapper 설정은 안전하게 JavaTimeModule 을
 * 넣어 둔다 - 나중에 날짜 필드가 추가돼도 조용히 깨지지 않게.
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
}
