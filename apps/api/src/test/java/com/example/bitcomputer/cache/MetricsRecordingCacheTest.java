package com.example.bitcomputer.cache;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import org.junit.jupiter.api.Test;
import org.springframework.cache.concurrent.ConcurrentMapCache;

import com.example.bitcomputer.observability.MetricCapture;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * @Cacheable 히트/미스는 put·evict 호출 여부와 무관하게 get(key) 한 번의 결과로만
 * 정해진다. put/evict/clear 는 여기서 세지 않는다 - 세면 @CacheEvict(allEntries=true)
 * 한 번마다 "미스"가 쌓인 것처럼 지표가 오염된다.
 */
class MetricsRecordingCacheTest {

    @Test
    void recordsMissWhenKeyAbsent() {
        MetricsRecordingCache cache = new MetricsRecordingCache(new ConcurrentMapCache("diagnoses"));

        try (MetricCapture capture = new MetricCapture()) {
            org.springframework.cache.Cache.ValueWrapper result = cache.get("missing-key");

            assertThat(result).isNull();
            assertThat(capture.sum("emr.cache.miss", Attributes.of(
                    AttributeKey.stringKey("cache"), "diagnoses"))).isEqualTo(1);
            assertThat(capture.sum("emr.cache.hit", Attributes.of(
                    AttributeKey.stringKey("cache"), "diagnoses"))).isEqualTo(0);
        }
    }

    @Test
    void recordsHitWhenKeyPresent() {
        MetricsRecordingCache cache = new MetricsRecordingCache(new ConcurrentMapCache("diagnoses"));
        cache.put("k1", "value");

        try (MetricCapture capture = new MetricCapture()) {
            org.springframework.cache.Cache.ValueWrapper result = cache.get("k1");

            assertThat(result).isNotNull();
            assertThat(result.get()).isEqualTo("value");
            assertThat(capture.sum("emr.cache.hit", Attributes.of(
                    AttributeKey.stringKey("cache"), "diagnoses"))).isEqualTo(1);
            assertThat(capture.sum("emr.cache.miss", Attributes.of(
                    AttributeKey.stringKey("cache"), "diagnoses"))).isEqualTo(0);
        }
    }

    @Test
    void putEvictClearDoNotRecordHitOrMiss() {
        MetricsRecordingCache cache = new MetricsRecordingCache(new ConcurrentMapCache("diagnoses"));

        try (MetricCapture capture = new MetricCapture()) {
            cache.put("k1", "value");
            cache.evict("k1");
            cache.clear();

            assertThat(capture.recorded("emr.cache.hit", Attributes.of(
                    AttributeKey.stringKey("cache"), "diagnoses"))).isEmpty();
            assertThat(capture.recorded("emr.cache.miss", Attributes.of(
                    AttributeKey.stringKey("cache"), "diagnoses"))).isEmpty();
        }
    }

    @Test
    void delegatesNameAndNativeCache() {
        ConcurrentMapCache delegate = new ConcurrentMapCache("depts");
        MetricsRecordingCache cache = new MetricsRecordingCache(delegate);

        assertThat(cache.getName()).isEqualTo("depts");
        assertThat(cache.getNativeCache()).isSameAs(delegate.getNativeCache());
    }
}
