package com.example.bitcomputer.cache;

import com.example.bitcomputer.observability.CacheMetrics;
import org.springframework.cache.Cache;

import java.util.concurrent.Callable;

/**
 * 캐시 적중·미스를 세기 위한 얇은 데코레이터. get(key) 에서만 계측한다 - put/evict/clear 는
 * @Cacheable 적중 여부와 무관해서(예: @CacheEvict(allEntries=true) 한 번마다 "미스"가
 * 쌓인 것처럼 지표가 오염되는 걸 막는다) 세지 않는다.
 *
 * <p>여기서 예외를 잡지 않는다 - delegate.get() 이 Redis 장애로 던지면 그대로 위로
 * 흘려보내고, Spring 의 AbstractCacheInvoker 가 {@link MetricsCacheErrorHandler} 로
 * 잡아 오류를 기록하고 삼킨다. 적중/미스 계측과 오류 계측을 겹치지 않게 분리하는 지점이
 * 바로 여기다.
 */
public class MetricsRecordingCache implements Cache {

    private final Cache delegate;

    public MetricsRecordingCache(Cache delegate) {
        this.delegate = delegate;
    }

    @Override
    public String getName() {
        return delegate.getName();
    }

    @Override
    public Object getNativeCache() {
        return delegate.getNativeCache();
    }

    @Override
    public ValueWrapper get(Object key) {
        ValueWrapper result = delegate.get(key);
        record(result != null);
        return result;
    }

    @Override
    public <T> T get(Object key, Class<T> type) {
        T result = delegate.get(key, type);
        record(result != null);
        return result;
    }

    @Override
    public <T> T get(Object key, Callable<T> valueLoader) {
        // sync=true 캐시 조회 경로. 이번 PR 대상 메서드는 sync 를 쓰지 않는다 -
        // 적중/미스 계측은 하지 않고 그대로 위임만 한다.
        return delegate.get(key, valueLoader);
    }

    @Override
    public void put(Object key, Object value) {
        delegate.put(key, value);
    }

    @Override
    public ValueWrapper putIfAbsent(Object key, Object value) {
        return delegate.putIfAbsent(key, value);
    }

    @Override
    public void evict(Object key) {
        delegate.evict(key);
    }

    @Override
    public boolean evictIfPresent(Object key) {
        return delegate.evictIfPresent(key);
    }

    @Override
    public void clear() {
        delegate.clear();
    }

    @Override
    public boolean invalidate() {
        return delegate.invalidate();
    }

    private void record(boolean hit) {
        if (hit) {
            CacheMetrics.hit(getName());
        } else {
            CacheMetrics.miss(getName());
        }
    }
}
