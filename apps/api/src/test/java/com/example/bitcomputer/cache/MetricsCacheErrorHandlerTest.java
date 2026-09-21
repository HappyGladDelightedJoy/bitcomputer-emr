package com.example.bitcomputer.cache;

import com.example.bitcomputer.observability.MetricCapture;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import org.junit.jupiter.api.Test;
import org.springframework.cache.concurrent.ConcurrentMapCache;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * Redis 가 죽어도 API 는 DB 로 폴백해 정상 응답해야 한다(예외를 삼킨다). 조용히
 * 묻히면 안 되므로 CacheMetrics.error 로 남긴다. 4 개 핸들러 전부가 이 계약을
 * 지키는지 확인한다.
 */
class MetricsCacheErrorHandlerTest {

    private final MetricsCacheErrorHandler handler = new MetricsCacheErrorHandler();
    private final ConcurrentMapCache cache = new ConcurrentMapCache("diagnoses");

    @Test
    void getErrorIsSwallowedAndRecorded() {
        try (MetricCapture capture = new MetricCapture()) {
            assertThatCode(() -> handler.handleCacheGetError(new RuntimeException("redis down"), cache, "k1"))
                    .doesNotThrowAnyException();
            assertThat(capture.sum("emr.cache.error", Attributes.of(
                    AttributeKey.stringKey("cache"), "diagnoses",
                    AttributeKey.stringKey("operation"), "get"))).isEqualTo(1);
        }
    }

    @Test
    void putErrorIsSwallowedAndRecorded() {
        try (MetricCapture capture = new MetricCapture()) {
            assertThatCode(() -> handler.handleCachePutError(new RuntimeException("redis down"), cache, "k1", "v1"))
                    .doesNotThrowAnyException();
            assertThat(capture.sum("emr.cache.error", Attributes.of(
                    AttributeKey.stringKey("cache"), "diagnoses",
                    AttributeKey.stringKey("operation"), "put"))).isEqualTo(1);
        }
    }

    @Test
    void evictErrorIsSwallowedAndRecorded() {
        try (MetricCapture capture = new MetricCapture()) {
            assertThatCode(() -> handler.handleCacheEvictError(new RuntimeException("redis down"), cache, "k1"))
                    .doesNotThrowAnyException();
            assertThat(capture.sum("emr.cache.error", Attributes.of(
                    AttributeKey.stringKey("cache"), "diagnoses",
                    AttributeKey.stringKey("operation"), "evict"))).isEqualTo(1);
        }
    }

    @Test
    void clearErrorIsSwallowedAndRecorded() {
        try (MetricCapture capture = new MetricCapture()) {
            assertThatCode(() -> handler.handleCacheClearError(new RuntimeException("redis down"), cache))
                    .doesNotThrowAnyException();
            assertThat(capture.sum("emr.cache.error", Attributes.of(
                    AttributeKey.stringKey("cache"), "diagnoses",
                    AttributeKey.stringKey("operation"), "clear"))).isEqualTo(1);
        }
    }
}
