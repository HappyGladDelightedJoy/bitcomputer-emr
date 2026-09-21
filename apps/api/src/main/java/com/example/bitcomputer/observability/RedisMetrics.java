package com.example.bitcomputer.observability;

import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;

/**
 * Redis 조회 실패 횟수. Redis 장애가 API 장애로 번지지 않게 fail-fast/단락시킨 지점에서 부른다
 * (예: JwtAuthenticationFilter 의 블랙리스트 조회). {@link DomainRuleMetrics} 와 같은 OTel API
 * 정적 유틸 패턴이다 - 에이전트가 없으면(compose·DR·테스트) no-op.
 *
 * <p>속성은 실패한 조회의 종류(operation)뿐이다. 토큰·키 원문은 절대 넣지 않는다.
 */
public final class RedisMetrics {
    private static final AttributeKey<String> OPERATION = AttributeKey.stringKey("operation");

    private RedisMetrics() {}

    /** operation 은 "token_blacklist_check" 처럼 고정된 종류 이름이다. 원문 키를 넣지 않는다. */
    public static void lookupFailed(String operation) {
        GlobalOpenTelemetry.getMeter("bitcomputer.redis")
                .counterBuilder("emr.redis.lookup_failed")
                .setUnit("{request}")
                .setDescription("Redis 조회가 실패해 단락(fail-fast)한 횟수")
                .build()
                .add(1, Attributes.of(OPERATION, operation));
    }
}
