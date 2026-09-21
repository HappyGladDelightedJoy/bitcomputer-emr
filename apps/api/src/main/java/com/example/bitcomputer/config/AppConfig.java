package com.example.bitcomputer.config;

import io.lettuce.core.ClientOptions;
import io.lettuce.core.SocketOptions;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.serializer.GenericJackson2JsonRedisSerializer;
import org.springframework.data.redis.serializer.StringRedisSerializer;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestTemplate;

import java.time.Duration;

@Configuration
public class AppConfig {

    private final int restTemplateConnectTimeoutMs;
    private final int restTemplateReadTimeoutMs;
    private final String redisHost;
    private final int redisPort;
    private final Duration redisCommandTimeout;
    private final Duration redisConnectTimeout;

    public AppConfig(
            @Value("${http.client.rest-template.connect-timeout-ms:5000}") int restTemplateConnectTimeoutMs,
            @Value("${http.client.rest-template.read-timeout-ms:180000}") int restTemplateReadTimeoutMs,
            @Value("${spring.data.redis.host}") String redisHost,
            @Value("${spring.data.redis.port}") int redisPort,
            // Lettuce 기본값(명령 60초·접속 10초)을 그대로 두면 Redis 장애 때
            // JwtAuthenticationFilter 의 블랙리스트 조회가 그만큼 요청 스레드를 붙잡아
            // API 전체가 함께 멎는다. 짧게 잡아 빨리 실패하고 503 으로 단락시킨다.
            // 프로퍼티가 없을 때 쓰는 기본값은 여기(코드)에 두고, application*.properties 로
            // 환경별로 덮을 수 있게 한다.
            //
            // 타입을 Duration 으로 받는다. spring.data.redis.timeout /
            // spring.data.redis.connect-timeout 은 Spring Boot 의 RedisProperties 가 쓰는
            // 이름을 그대로 빌려 썼는데, 거기서는 Duration 계약이라 "2s"·"PT2S" 가 정상
            // 값이다. 여기 타입을 long(밀리초 고정)으로 두면 같은 이름인데 계약이 달라
            // Boot 문서대로 값을 주면 String→long 변환 실패로 기동조차 못 했다. Duration 은
            // 단위 없는 숫자(예: "2000")를 밀리초로 해석하므로 REDIS_COMMAND_TIMEOUT_MS=2000
            // 같은 기존 값도 그대로 통하고, "2s"·"PT2S" 도 이제 받아들인다.
            @Value("${spring.data.redis.timeout:2000}") Duration redisCommandTimeout,
            @Value("${spring.data.redis.connect-timeout:2000}") Duration redisConnectTimeout) {
        this.restTemplateConnectTimeoutMs = restTemplateConnectTimeoutMs;
        this.restTemplateReadTimeoutMs = restTemplateReadTimeoutMs;
        this.redisHost = redisHost;
        this.redisPort = redisPort;
        this.redisCommandTimeout = redisCommandTimeout;
        this.redisConnectTimeout = redisConnectTimeout;
    }

    @Bean
    public LettuceConnectionFactory redisConnectionFactory() {
        RedisStandaloneConfiguration redisConfig = new RedisStandaloneConfiguration();
        redisConfig.setHostName(redisHost);
        redisConfig.setPort(redisPort);

        ClientOptions clientOptions = ClientOptions.builder()
                .socketOptions(SocketOptions.builder()
                        .connectTimeout(redisConnectTimeout)
                        .build())
                .build();
        LettuceClientConfiguration clientConfiguration = LettuceClientConfiguration.builder()
                .commandTimeout(redisCommandTimeout)
                .clientOptions(clientOptions)
                .build();

        return new LettuceConnectionFactory(redisConfig, clientConfiguration);
    }

    @Bean
    public RedisTemplate<String, Object> redisTemplate(LettuceConnectionFactory connectionFactory) {
        RedisTemplate<String, Object> template = new RedisTemplate<>();
        template.setConnectionFactory(connectionFactory);
        template.setKeySerializer(new StringRedisSerializer());
        template.setValueSerializer(new GenericJackson2JsonRedisSerializer());
        return template;
    }

    @Bean
    public RestTemplate restTemplate() {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(restTemplateConnectTimeoutMs);
        factory.setReadTimeout(restTemplateReadTimeoutMs);
        return new RestTemplate(factory);
    }
}
