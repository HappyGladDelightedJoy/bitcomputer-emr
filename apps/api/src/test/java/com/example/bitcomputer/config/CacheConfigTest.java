package com.example.bitcomputer.config;

import com.example.bitcomputer.cache.CacheNames;
import com.example.bitcomputer.model.DiagnoseDTO;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.boot.autoconfigure.cache.RedisCacheManagerBuilderCustomizer;
import org.springframework.data.redis.cache.RedisCacheConfiguration;
import org.springframework.data.redis.cache.RedisCacheManager;
import org.springframework.data.redis.connection.RedisConnectionFactory;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CacheManager 빈은 직접 만들지 않는다(Boot 자동구성 + spring.cache.type 이 고르게 둔다).
 * 대신 여기 RedisCacheConfiguration 값 객체가 그 자동구성의 cacheDefaults 로 들어가므로,
 * 이 객체 하나만 검증하면 이름을 등록하지 않은 캐시까지 전부 같은 프리픽스·직렬화기를
 * 물려받는다는 걸 고정할 수 있다. TTL 만은 캐시별로 갈리므로(기준 데이터 600초 / 환자·진료
 * 120초) 커스터마이저가 실제로 빌더에 넣는 설정을 꺼내 따로 본다.
 */
class CacheConfigTest {

    private final CacheConfig cacheConfig = new CacheConfig();
    private final RedisCacheConfiguration redisCacheConfiguration = cacheConfig.redisCacheConfiguration();

    /** JWT 액세스 토큰 수명. 캐시 키와 로그아웃 블랙리스트 키가 같은 축출 풀(volatile-lru)을 쓴다. */
    private static final Duration JWT_ACCESS_TOKEN_TTL = Duration.ofSeconds(28800);

    @Test
    void ttlIsShorterThanJwtAccessTokenLifetime() {
        assertThat(redisCacheConfiguration.getTtl()).isLessThan(JWT_ACCESS_TOKEN_TTL);
        assertThat(redisCacheConfiguration.getTtl()).isEqualTo(Duration.ofSeconds(600));
    }

    @Test
    void keyPrefixIsVersioned() {
        // 키 형식(구분자)이 바뀌었으므로 v1 옛 키와 섞이면 안 된다 - 옛 키는 TTL 로 사라진다.
        String prefix = redisCacheConfiguration.getKeyPrefixFor("diagnoses");
        assertThat(prefix).startsWith("emr:v2:");
        assertThat(prefix).contains("diagnoses");
    }

    @Test
    void referenceCachesKeepTheSixHundredSecondTtl() {
        for (String name : CacheNames.REFERENCE) {
            assertThat(configurationFor(name))
                    .as("기준 데이터 캐시 %s", name)
                    .hasValueSatisfying(config ->
                            assertThat(config.getTtl()).isEqualTo(Duration.ofSeconds(600)));
        }
    }

    @Test
    void phiCachesUseAMuchShorterTtl() {
        // 환자·진료는 스테일 허용 범위가 기준 데이터보다 훨씬 좁다.
        for (String name : CacheNames.PHI) {
            assertThat(configurationFor(name))
                    .as("환자·진료 캐시 %s", name)
                    .hasValueSatisfying(config ->
                            assertThat(config.getTtl()).isEqualTo(Duration.ofSeconds(120)));
        }
    }

    @Test
    void everyRegisteredCacheTtlIsShorterThanTheJwtAccessToken() {
        for (String name : registeredCacheNames()) {
            assertThat(configurationFor(name))
                    .as(name)
                    .hasValueSatisfying(config ->
                            assertThat(config.getTtl()).isLessThan(JWT_ACCESS_TOKEN_TTL));
        }
    }

    @Test
    void everyCacheNameIsRegisteredExactlyOnce() {
        // 이름을 한 묶음에만 넣었는지 본다 - 두 묶음에 걸치면 어느 TTL 이 이기는지가
        // Map 구성 순서에 달리게 된다.
        assertThat(CacheNames.REFERENCE).doesNotContainAnyElementsOf(CacheNames.PHI);
        assertThat(registeredCacheNames())
                .containsExactlyInAnyOrderElementsOf(
                        java.util.stream.Stream.concat(CacheNames.REFERENCE.stream(), CacheNames.PHI.stream())
                                .toList());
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

    private RedisCacheManager.RedisCacheManagerBuilder customizedBuilder() {
        RedisCacheManagerBuilderCustomizer customizer =
                cacheConfig.redisCacheManagerBuilderCustomizer(redisCacheConfiguration);
        RedisCacheManager.RedisCacheManagerBuilder builder =
                RedisCacheManager.builder(Mockito.mock(RedisConnectionFactory.class));
        customizer.customize(builder);
        return builder;
    }

    private Optional<RedisCacheConfiguration> configurationFor(String cacheName) {
        return customizedBuilder().getCacheConfigurationFor(cacheName);
    }

    private java.util.Set<String> registeredCacheNames() {
        return customizedBuilder().getConfiguredCaches();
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
