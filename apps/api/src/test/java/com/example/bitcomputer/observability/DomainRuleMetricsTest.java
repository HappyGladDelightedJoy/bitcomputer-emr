package com.example.bitcomputer.observability;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

class DomainRuleMetricsTest {
    @Test
    void noopWithoutSdk() {
        assertThatCode(() -> DomainRuleMetrics.rejected("patient", "required_field_missing")).doesNotThrowAnyException();
    }

    @Test
    void countsByEntityAndRule() {
        try (MetricCapture capture = new MetricCapture()) {
            DomainRuleMetrics.rejected("history_diagnose", "duplicate_code");
            DomainRuleMetrics.rejected("history_diagnose", "duplicate_code");
            assertThat(capture.sum("emr.domain.rule_rejected", Attributes.of(
                    AttributeKey.stringKey("entity"), "history_diagnose",
                    AttributeKey.stringKey("rule"), "duplicate_code"))).isEqualTo(2);
        }
    }
}
