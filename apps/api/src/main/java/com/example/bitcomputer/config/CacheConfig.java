package com.example.bitcomputer.config;

import com.example.bitcomputer.cache.CacheNames;
import com.example.bitcomputer.cache.CacheObjectMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.boot.autoconfigure.cache.RedisCacheManagerBuilderCustomizer;
import org.springframework.cache.annotation.EnableCaching;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.cache.RedisCacheConfiguration;
import org.springframework.data.redis.serializer.GenericJackson2JsonRedisSerializer;
import org.springframework.data.redis.serializer.RedisSerializationContext;

import java.time.Duration;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * 기준 데이터(진단명·상병명·부서) 읽기 캐시.
 *
 * <p><b>CacheManager 빈을 여기서 직접 만들지 않는다.</b> Boot 자동구성(spring.cache.type)이
 * 고르게 둔다 - 직접 만들면 spring.cache.type=simple 로 테스트를 실 Redis 없이 돌리는
 * 스위치가 먹히지 않는다(우리 빈이 항상 이겨서 Boot 가 simple 로 바꿀 수 없다).
 *
 * <p>대신 Boot 의 RedisCacheManager 자동구성이 주워 가는 두 가지만 제공한다:
 * {@link RedisCacheConfiguration}(cacheDefaults) 와 {@link RedisCacheManagerBuilderCustomizer}.
 * 이 둘은 spring.cache.type=redis 가 아닐 때는 그냥 쓰이지 않는 고아 빈으로 남는다.
 *
 * <p>기본 직렬화기를 JSON 으로 고정한다. 이 레포 DTO·엔티티에는 Serializable 이 하나도
 * 없어서, 기본값(JDK 직렬화)으로 남으면 여기서 등록하지 않은 캐시 이름이 생겼을 때도
 * 조용히 실패한다 - cacheDefaults 하나로 등록 여부와 무관하게 전부 JSON 을 쓰게 한다.
 */
@Configuration
@EnableCaching
public class CacheConfig {

    /** JWT 액세스 토큰 수명(28800초)보다 짧게 잡는다. 캐시 키와 로그아웃 블랙리스트 키가
     *  같은 축출 풀(maxmemory-policy=volatile-lru)을 쓰므로 여유를 크게 둔다. */
    static final Duration TTL = Duration.ofSeconds(600);

    /** prod 는 레플리카 2~3개로 롤링 배포된다. DTO 모양이 바뀌면 옛 JSON 을 새 파드가
     *  못 읽는다 - 배포 때 이 버전을 올리면 자연히 새 키 공간으로 옮겨간다. */
    static final String KEY_PREFIX = "emr:v1:";

    @Bean
    public RedisCacheConfiguration redisCacheConfiguration() {
        ObjectMapper mapper = CacheObjectMapper.build();
        GenericJackson2JsonRedisSerializer serializer = new GenericJackson2JsonRedisSerializer(mapper);
        return RedisCacheConfiguration.defaultCacheConfig()
                .entryTtl(TTL)
                .disableCachingNullValues()
                .prefixCacheNameWith(KEY_PREFIX)
                .serializeValuesWith(RedisSerializationContext.SerializationPair.fromSerializer(serializer));
    }

    /**
     * 이번 PR 대상 캐시 이름을 명시적으로 등록한다. 등록하지 않은 이름도 위
     * cacheDefaults 를 그대로 물려받아 안전하지만(JSON), 이름을 등록해 두면 나중에
     * 캐시별로 TTL 을 달리할 때 여기 한 곳만 고치면 된다.
     */
    @Bean
    public RedisCacheManagerBuilderCustomizer redisCacheManagerBuilderCustomizer(
            RedisCacheConfiguration redisCacheConfiguration) {
        Map<String, RedisCacheConfiguration> perCacheConfigurations = Stream.of(
                        CacheNames.DIAGNOSES, CacheNames.DIAGNOSE,
                        CacheNames.DISEASES, CacheNames.DISEASE,
                        CacheNames.DEPTS)
                .collect(Collectors.toMap(name -> name, name -> redisCacheConfiguration));
        return builder -> builder.withInitialCacheConfigurations(perCacheConfigurations);
    }
}
