package com.example.bitcomputer.cache;

import com.example.bitcomputer.observability.CacheMetrics;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.cache.Cache;
import org.springframework.cache.interceptor.CacheErrorHandler;

/**
 * Redis 캐시 조작이 실패해도 API 는 DB 로 폴백해 정상 응답해야 한다 - 여기서 예외를
 * 삼킨다. 조용히 묻히면 안 되므로 {@link CacheMetrics#error} 로 남긴다.
 */
public class MetricsCacheErrorHandler implements CacheErrorHandler {
    private static final Logger log = LoggerFactory.getLogger(MetricsCacheErrorHandler.class);

    @Override
    public void handleCacheGetError(RuntimeException exception, Cache cache, Object key) {
        record(cache, "get", exception);
    }

    @Override
    public void handleCachePutError(RuntimeException exception, Cache cache, Object key, Object value) {
        record(cache, "put", exception);
    }

    @Override
    public void handleCacheEvictError(RuntimeException exception, Cache cache, Object key) {
        record(cache, "evict", exception);
    }

    @Override
    public void handleCacheClearError(RuntimeException exception, Cache cache) {
        record(cache, "clear", exception);
    }

    private void record(Cache cache, String operation, RuntimeException exception) {
        log.warn("Redis 캐시 {} 실패로 DB 로 폴백한다. cache={}", operation, cache.getName(), exception);
        CacheMetrics.error(cache.getName(), operation);
    }
}
