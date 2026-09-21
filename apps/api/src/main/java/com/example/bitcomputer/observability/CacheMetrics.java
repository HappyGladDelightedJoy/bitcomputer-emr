package com.example.bitcomputer.observability;

import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.metrics.LongCounter;

/**
 * 읽기 캐시(@Cacheable) 적중·미스·오류. ElastiCache 자체 적중률은 로그아웃 토큰
 * 블랙리스트 EXISTS 조회와 같은 인스턴스에 섞여 못 쓰므로, 캐시 이름 단위로 앱에서
 * 직접 낸다. {@link DomainRuleMetrics}·{@link RedisMetrics} 와 같은 OTel API 정적
 * 유틸 패턴이다 - 에이전트가 없으면(compose·DR·테스트) no-op.
 *
 * <p>속성은 캐시 이름(과 오류일 때 조작 종류)뿐이다. 캐시 키 원문은 절대 넣지 않는다.
 */
public final class CacheMetrics {
    private static final AttributeKey<String> CACHE = AttributeKey.stringKey("cache");
    private static final AttributeKey<String> OPERATION = AttributeKey.stringKey("operation");

    private CacheMetrics() {}

    public static void hit(String cacheName) {
        counter("emr.cache.hit", "캐시 적중 수").add(1, Attributes.of(CACHE, cacheName));
    }

    public static void miss(String cacheName) {
        counter("emr.cache.miss", "캐시 미스 수").add(1, Attributes.of(CACHE, cacheName));
    }

    /** operation 은 "get"·"put"·"evict"·"clear" 처럼 고정된 종류 이름이다. */
    public static void error(String cacheName, String operation) {
        counter("emr.cache.error", "Redis 캐시 조작이 실패해 CacheErrorHandler 가 삼킨 횟수")
                .add(1, Attributes.of(CACHE, cacheName, OPERATION, operation));
    }

    private static LongCounter counter(String name, String description) {
        return GlobalOpenTelemetry.getMeter("bitcomputer.cache")
                .counterBuilder(name)
                .setUnit("{request}")
                .setDescription(description)
                .build();
    }
}
