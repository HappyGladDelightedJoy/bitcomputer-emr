package com.example.bitcomputer.config;

import io.lettuce.core.SocketOptions;
import io.lettuce.core.SslVerifyMode;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.data.redis.LettuceClientConfigurationBuilderCustomizer;
import org.springframework.boot.autoconfigure.data.redis.LettuceClientOptionsBuilderCustomizer;
import org.springframework.boot.autoconfigure.data.redis.RedisProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.ssl.SslBundles;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.serializer.GenericJackson2JsonRedisSerializer;
import org.springframework.data.redis.serializer.StringRedisSerializer;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.util.Assert;
import org.springframework.web.client.RestTemplate;

import java.security.KeyStoreException;
import java.time.Duration;

@Configuration
@EnableConfigurationProperties(RedisProperties.class)
public class AppConfig {

    @Value("${http.client.rest-template.connect-timeout-ms:5000}")
    private int restTemplateConnectTimeoutMs;

    @Value("${http.client.rest-template.read-timeout-ms:180000}")
    private int restTemplateReadTimeoutMs;

    // Boot가 ConnectionFactory를 생성해야 표준 Redis AUTH와 SSL bundle 설정이 함께 적용된다.
    @Bean
    public LettuceClientConfigurationBuilderCustomizer redisClientConfiguration(
            RedisProperties properties,
            ObjectProvider<SslBundles> sslBundles,
            @Value("${emr.redis.ssl.verify-mode:FULL}") String verifyMode) throws KeyStoreException {
        Assert.isTrue("FULL".equals(verifyMode) || "CA".equals(verifyMode),
                "emr.redis.ssl.verify-mode must be FULL or CA");

        if ("CA".equals(verifyMode)) {
            Assert.isTrue(properties.getSsl().isEnabled(), "Redis CA verification requires TLS enabled");
            String bundleName = properties.getSsl().getBundle();
            Assert.hasText(bundleName, "Redis CA verification requires an SSL trust bundle");
            var trustStore = sslBundles.getObject().getBundle(bundleName).getStores().getTrustStore();
            Assert.isTrue(trustStore != null && trustStore.size() > 0,
                    "Redis CA verification requires a non-empty trust store");
        }

        Duration commandTimeout = properties.getTimeout() != null
                ? properties.getTimeout() : Duration.ofSeconds(2);
        return builder -> {
            // Redis 장애가 API 요청 스레드를 오래 점유하지 않도록 명령 타임아웃을 제한한다.
            builder.commandTimeout(commandTimeout);
            if ("CA".equals(verifyMode)) {
                // Memorystore 인증서의 CA 체인은 검증하고 호스트 이름 비교만 생략한다.
                builder.useSsl().verifyPeer(SslVerifyMode.CA);
            }
        };
    }

    @Bean
    public LettuceClientOptionsBuilderCustomizer redisSocketOptions(RedisProperties properties) {
        Duration connectTimeout = properties.getConnectTimeout() != null
                ? properties.getConnectTimeout() : Duration.ofSeconds(2);
        return builder -> builder.socketOptions(
                SocketOptions.builder().connectTimeout(connectTimeout).build());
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
