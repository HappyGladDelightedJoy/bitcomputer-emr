package com.example.bitcomputer.cache;

import com.example.bitcomputer.config.CacheErrorHandlingConfig;
import com.example.bitcomputer.observability.MetricCapture;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.cache.annotation.EnableCaching;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.stereotype.Service;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.junit.jupiter.SpringExtension;

import java.util.Collection;
import java.util.List;
import java.util.concurrent.Callable;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 실제 CacheErrorHandlingConfig 배선(에러 핸들러·캐시 리졸버)을 진짜 Spring AOP
 * 프록시로 돌려, Redis 가 죽어도(get 이 예외를 던져도) @Cacheable 메서드가 예외
 * 없이 DB(메서드 본문)로 폴백하고 오류 지표가 남는지 끝까지 확인한다.
 *
 * spring.cache.type=simple 인 SpringBootTest 만으로는 이 경로를 검증할 수 없다 -
 * ConcurrentMapCache 는 절대 던지지 않는다. 그래서 여기서는 항상 던지는 가짜
 * CacheManager 를 직접 준다(진짜 Redis 는 필요 없다 - 이 프록시 배선 자체가
 * 검증 대상이다).
 */
@ExtendWith(SpringExtension.class)
@ContextConfiguration(classes = {
        CacheErrorFallbackIntegrationTest.ThrowingCacheConfig.class,
        CacheErrorHandlingConfig.class
})
class CacheErrorFallbackIntegrationTest {

    @Autowired
    private ProbeService probeService;

    @Test
    void cacheableMethodFallsBackToMethodBodyWhenCacheGetThrows() {
        try (MetricCapture capture = new MetricCapture()) {
            String result = probeService.load("k1");

            assertThat(result).isEqualTo("db:k1");
            assertThat(capture.sum("emr.cache.error", Attributes.of(
                    AttributeKey.stringKey("cache"), "probe",
                    AttributeKey.stringKey("operation"), "get"))).isEqualTo(1);
        }
    }

    @Configuration
    @EnableCaching
    static class ThrowingCacheConfig {

        @Bean
        CacheManager cacheManager() {
            return new CacheManager() {
                private final Cache throwing = new AlwaysThrowingCache();

                @Override
                public Cache getCache(String name) {
                    return throwing;
                }

                @Override
                public Collection<String> getCacheNames() {
                    return List.of("probe");
                }
            };
        }

        @Bean
        ProbeService probeService() {
            return new ProbeService();
        }
    }

    static class ProbeService {
        @Cacheable("probe")
        public String load(String key) {
            return "db:" + key;
        }
    }

    private static final class AlwaysThrowingCache implements Cache {
        @Override
        public String getName() {
            return "probe";
        }

        @Override
        public Object getNativeCache() {
            return this;
        }

        @Override
        public ValueWrapper get(Object key) {
            throw new RuntimeException("redis down");
        }

        @Override
        public <T> T get(Object key, Class<T> type) {
            throw new RuntimeException("redis down");
        }

        @Override
        public <T> T get(Object key, Callable<T> valueLoader) {
            throw new RuntimeException("redis down");
        }

        @Override
        public void put(Object key, Object value) {
            throw new RuntimeException("redis down");
        }

        @Override
        public void evict(Object key) {
            throw new RuntimeException("redis down");
        }

        @Override
        public void clear() {
            throw new RuntimeException("redis down");
        }
    }
}
