package com.example.bitcomputer.observability;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

class CacheMetricsTest {

    @Test
    void noopWithoutSdk() {
        assertThatCode(() -> {
            CacheMetrics.hit("diagnoses");
            CacheMetrics.miss("diagnoses");
            CacheMetrics.error("diagnoses", "get");
        }).doesNotThrowAnyException();
    }

    @Test
    void countsHitsByCacheName() {
        try (MetricCapture capture = new MetricCapture()) {
            CacheMetrics.hit("diagnoses");
            CacheMetrics.hit("diagnoses");
            CacheMetrics.hit("diseases");

            assertThat(capture.sum("emr.cache.hit", Attributes.of(
                    AttributeKey.stringKey("cache"), "diagnoses"))).isEqualTo(2);
            assertThat(capture.sum("emr.cache.hit", Attributes.of(
                    AttributeKey.stringKey("cache"), "diseases"))).isEqualTo(1);
        }
    }

    @Test
    void countsMissesByCacheName() {
        try (MetricCapture capture = new MetricCapture()) {
            CacheMetrics.miss("depts");

            assertThat(capture.sum("emr.cache.miss", Attributes.of(
                    AttributeKey.stringKey("cache"), "depts"))).isEqualTo(1);
        }
    }

    @Test
    void countsErrorsByCacheNameAndOperation() {
        try (MetricCapture capture = new MetricCapture()) {
            CacheMetrics.error("diagnoses", "get");
            CacheMetrics.error("diagnoses", "get");
            CacheMetrics.error("diagnoses", "evict");

            assertThat(capture.sum("emr.cache.error", Attributes.of(
                    AttributeKey.stringKey("cache"), "diagnoses",
                    AttributeKey.stringKey("operation"), "get"))).isEqualTo(2);
            assertThat(capture.sum("emr.cache.error", Attributes.of(
                    AttributeKey.stringKey("cache"), "diagnoses",
                    AttributeKey.stringKey("operation"), "evict"))).isEqualTo(1);
        }
    }
}
