package com.example.bitcomputer.config;

import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * AppConfig 가 손으로 만드는 LettuceConnectionFactory 에 명령·접속 타임아웃이
 * 실제로 반영되는지 본다. Lettuce 기본값(명령 60초·접속 10초)을 그대로 두면
 * Redis 장애 때 요청 스레드가 그만큼 붙잡혀 API 전체가 함께 멎는다(JwtAuthenticationFilter
 * 참고). Spring 컨텍스트 없이 생성자만으로 검증해 Redis 없이도 빠르게 돈다.
 */
class AppConfigTest {

    @Test
    void appliesConfiguredRedisTimeoutsToTheFactory() {
        AppConfig config = new AppConfig(5000, 180000, "localhost", 6379, 1500, 1200);

        LettuceConnectionFactory factory = config.redisConnectionFactory();

        assertThat(factory.getClientConfiguration().getCommandTimeout())
                .as("spring.data.redis.timeout 값이 명령 타임아웃에 반영돼야 한다")
                .isEqualTo(Duration.ofMillis(1500));
        assertThat(factory.getClientConfiguration().getClientOptions())
                .as("접속 타임아웃을 실어줄 ClientOptions 가 있어야 한다")
                .isPresent();
        assertThat(factory.getClientConfiguration().getClientOptions().get().getSocketOptions().getConnectTimeout())
                .as("spring.data.redis.connect-timeout 값이 접속 타임아웃에 반영돼야 한다")
                .isEqualTo(Duration.ofMillis(1200));
    }

    @Test
    void defaultTimeoutsAreFarShorterThanLettuceDefaults() {
        // properties 가 없을 때 코드 기본값이 쓰인다. Lettuce 기본값(명령 60초·접속 10초)보다
        // 훨씬 짧아야 Redis 장애가 API 스레드를 오래 붙잡지 않는다.
        AppConfig config = new AppConfig(5000, 180000, "localhost", 6379, 2000, 2000);

        LettuceConnectionFactory factory = config.redisConnectionFactory();

        assertThat(factory.getClientConfiguration().getCommandTimeout())
                .isLessThanOrEqualTo(Duration.ofSeconds(5));
        assertThat(factory.getClientConfiguration().getClientOptions().get().getSocketOptions().getConnectTimeout())
                .isLessThanOrEqualTo(Duration.ofSeconds(5));
    }
}
