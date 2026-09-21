package com.example.bitcomputer.observability;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

class RedisMetricsTest {

    @Test
    void noopWithoutSdk() {
        assertThatCode(() -> RedisMetrics.lookupFailed("token_blacklist_check")).doesNotThrowAnyException();
    }

    @Test
    void countsFailuresByOperation() {
        try (MetricCapture capture = new MetricCapture()) {
            RedisMetrics.lookupFailed("token_blacklist_check");
            RedisMetrics.lookupFailed("token_blacklist_check");

            assertThat(capture.sum("emr.redis.lookup_failed", Attributes.of(
                    AttributeKey.stringKey("operation"), "token_blacklist_check"))).isEqualTo(2);
        }
    }
}
