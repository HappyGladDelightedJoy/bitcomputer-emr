package com.example.bitcomputer.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.data.redis.LettuceClientConfigurationBuilderCustomizer;
import org.springframework.boot.autoconfigure.data.redis.RedisProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.ssl.SslBundles;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import io.lettuce.core.SslVerifyMode;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.serializer.GenericJackson2JsonRedisSerializer;
import org.springframework.data.redis.serializer.StringRedisSerializer;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestTemplate;
import org.springframework.util.Assert;

import java.security.KeyStoreException;

@Configuration
@EnableConfigurationProperties(RedisProperties.class)
public class AppConfig {

    @Value("${http.client.rest-template.connect-timeout-ms:5000}")
    private int restTemplateConnectTimeoutMs;

    @Value("${http.client.rest-template.read-timeout-ms:180000}")
    private int restTemplateReadTimeoutMs;

    // Boot owns the connection factory so standard Redis AUTH and SSL bundle properties apply.
    @Bean
    public LettuceClientConfigurationBuilderCustomizer redisTlsVerification(
            RedisProperties properties, ObjectProvider<SslBundles> sslBundles,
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
            // CA validates the certificate chain but omits hostname matching for Memorystore.
            // Never use disablePeerVerification or SslVerifyMode.NONE.
            return builder -> builder.useSsl().verifyPeer(SslVerifyMode.CA);
        }
        return builder -> { };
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
