package com.example.bitcomputer.config;

import com.example.bitcomputer.cache.MetricsCacheErrorHandler;
import com.example.bitcomputer.cache.MetricsCacheResolver;
import org.springframework.cache.CacheManager;
import org.springframework.cache.annotation.CachingConfigurer;
import org.springframework.cache.interceptor.CacheErrorHandler;
import org.springframework.cache.interceptor.CacheResolver;
import org.springframework.context.annotation.Configuration;

/**
 * CacheManager 는 새로 만들지 않고, Boot 가 spring.cache.type 을 보고 고른 것(Redis 또는
 * 테스트의 simple)을 그대로 주입받아 되돌려준다 - errorHandler 와 cacheResolver 만
 * 갈아 끼운다.
 *
 * <p>CachingConfigurer 를 구현하는 순간 cacheManager() 를 반드시 채워야 한다(기본
 * 구현은 null). 비워 두면 Spring 이 CacheManager 를 못 찾아 캐싱 자체가 죽는다 - 이
 * 클래스를 별도 @Configuration 으로 뺀 이유이기도 하다. CacheConfig 안에 같이 두면
 * "CacheManager 빈을 만들려면 CacheConfig 의 @Bean 들이 먼저 있어야 하는데, 그 @Bean
 * 들은 CacheConfig 인스턴스가 있어야 호출된다" 는 순환이 생긴다. 여기서는 이미
 * 만들어진 CacheManager 빈만 받으므로 순환이 없다.
 */
@Configuration
public class CacheErrorHandlingConfig implements CachingConfigurer {

    private final CacheManager cacheManager;

    public CacheErrorHandlingConfig(CacheManager cacheManager) {
        this.cacheManager = cacheManager;
    }

    @Override
    public CacheManager cacheManager() {
        return cacheManager;
    }

    @Override
    public CacheResolver cacheResolver() {
        return new MetricsCacheResolver(cacheManager);
    }

    @Override
    public CacheErrorHandler errorHandler() {
        return new MetricsCacheErrorHandler();
    }
}
