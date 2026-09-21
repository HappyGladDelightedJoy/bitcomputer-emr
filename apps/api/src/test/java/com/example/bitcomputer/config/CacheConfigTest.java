package com.example.bitcomputer.config;

import com.example.bitcomputer.model.DiagnoseDTO;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.cache.RedisCacheConfiguration;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CacheManager 빈은 직접 만들지 않는다(Boot 자동구성 + spring.cache.type 이 고르게 둔다).
 * 대신 여기 RedisCacheConfiguration 값 객체가 그 자동구성의 cacheDefaults 로 들어가므로,
 * 이 객체 하나만 검증하면 diagnoses/diseases/depts 뿐 아니라 여기서 이름을 등록하지 않은
 * 캐시까지 전부 같은 TTL·프리픽스·직렬화기를 물려받는다는 걸 고정할 수 있다.
 */
class CacheConfigTest {

    private final CacheConfig cacheConfig = new CacheConfig();
    private final RedisCacheConfiguration redisCacheConfiguration = cacheConfig.redisCacheConfiguration();

    @Test
    void ttlIsShorterThanJwtAccessTokenLifetime() {
        // 캐시 키와 로그아웃 블랙리스트 키가 같은 축출 풀(volatile-lru)을 쓴다.
        // 액세스 토큰 수명(28800s)보다 짧아야 한다.
        assertThat(redisCacheConfiguration.getTtl()).isLessThan(Duration.ofSeconds(28800));
        assertThat(redisCacheConfiguration.getTtl()).isEqualTo(Duration.ofSeconds(600));
    }

    @Test
    void keyPrefixIsVersioned() {
        String prefix = redisCacheConfiguration.getKeyPrefixFor("diagnoses");
        assertThat(prefix).startsWith("emr:v1:");
        assertThat(prefix).contains("diagnoses");
    }

    @Test
    void defaultValueSerializationIsJsonNotJdk() {
        // JDK 직렬화 스트림은 항상 매직 바이트 0xAC 0xED 로 시작한다. 이 DTO 들에는
        // Serializable 이 없어서, 기본값(JDK)으로 남아 있었다면 여기서 바로
        // NotSerializableException 이 났을 것이다 - 그게 바로 "등록하지 않은 캐시
        // 이름이 생기면 조용히 실패한다"던 함정이다.
        byte[] serialized = toBytes(redisCacheConfiguration.getValueSerializationPair().write(sampleDto()));

        assertThat(serialized[0]).isNotEqualTo((byte) 0xAC);
        assertThat(serialized[1]).isNotEqualTo((byte) 0xED);
        String asText = new String(serialized, StandardCharsets.UTF_8);
        assertThat(asText).startsWith("{");
    }

    @Test
    void unregisteredCacheNameStillUsesJsonSafely() {
        // registered 여부와 무관하게 cacheDefaults 하나만 쓰인다 - 등록하지 않은
        // 이름(예: 다음 PR 이 실수로 빼먹은 캐시)도 이 값 객체를 그대로 물려받는다.
        ByteBuffer serialized = redisCacheConfiguration.getValueSerializationPair().write(sampleDto());
        Object roundTripped = redisCacheConfiguration.getValueSerializationPair().read(serialized);

        assertThat(roundTripped).isInstanceOf(DiagnoseDTO.class);
    }

    private byte[] toBytes(ByteBuffer buffer) {
        byte[] bytes = new byte[buffer.remaining()];
        buffer.duplicate().get(bytes);
        return bytes;
    }

    private DiagnoseDTO sampleDto() {
        DiagnoseDTO dto = new DiagnoseDTO();
        dto.setId(1);
        dto.setCode("A01");
        dto.setName("감기");
        return dto;
    }
}
