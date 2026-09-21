package com.example.bitcomputer.cache;

import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.cache.interceptor.AbstractCacheResolver;
import org.springframework.cache.interceptor.CacheOperationInvocationContext;

import java.util.Collection;
import java.util.LinkedHashSet;

/**
 * CacheManager 는 새로 만들지 않는다 - Boot 자동구성이 spring.cache.type(redis/simple)을
 * 보고 고른 것을 그대로 받아 쓴다. 거기서 꺼낸 Cache 만 {@link MetricsRecordingCache} 로
 * 감싸 적중·미스를 센다.
 */
public class MetricsCacheResolver extends AbstractCacheResolver {

    public MetricsCacheResolver(CacheManager cacheManager) {
        super(cacheManager);
    }

    @Override
    protected Collection<String> getCacheNames(CacheOperationInvocationContext<?> context) {
        return context.getOperation().getCacheNames();
    }

    @Override
    public Collection<? extends Cache> resolveCaches(CacheOperationInvocationContext<?> context) {
        Collection<? extends Cache> resolved = super.resolveCaches(context);
        Collection<Cache> wrapped = new LinkedHashSet<>();
        for (Cache cache : resolved) {
            wrapped.add(new MetricsRecordingCache(cache));
        }
        return wrapped;
    }
}
