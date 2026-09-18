package com.example.bitcomputer.observability;

import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;

/**
 * 앱 검증이 요청을 거절한 횟수. 거절이 늘면 화면·연동 쪽 문제이고, DB 대조 뷰
 * (emr_observability.integrity_checks)의 위반이 늘면 저장 경로가 이 검증을 우회한 것이다.
 * 속성은 고정 목록의 entity·rule 뿐이다. 입력값·식별자는 넣지 않는다.
 */
public final class DomainRuleMetrics {
    private static final AttributeKey<String> ENTITY = AttributeKey.stringKey("entity");
    private static final AttributeKey<String> RULE = AttributeKey.stringKey("rule");

    private DomainRuleMetrics() {}

    public static void rejected(String entity, String rule) {
        GlobalOpenTelemetry.getMeter("bitcomputer.domain")
                .counterBuilder("emr.domain.rule_rejected")
                .setUnit("{request}")
                .setDescription("앱 검증 규칙이 거절한 요청 수")
                .build()
                .add(1, Attributes.of(ENTITY, entity, RULE, rule));
    }
}
