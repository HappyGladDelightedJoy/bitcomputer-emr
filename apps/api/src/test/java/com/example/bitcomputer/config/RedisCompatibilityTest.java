package com.example.bitcomputer.config;

import io.lettuce.core.SslVerifyMode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.data.redis.RedisAutoConfiguration;
import org.springframework.boot.autoconfigure.ssl.SslAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.serializer.GenericJackson2JsonRedisSerializer;
import org.springframework.data.redis.serializer.StringRedisSerializer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RedisCompatibilityTest {
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(SslAutoConfiguration.class, RedisAutoConfiguration.class))
            .withUserConfiguration(AppConfig.class)
            .withPropertyValues("spring.data.redis.host=legacy-redis", "spring.data.redis.port=6380");

    private ApplicationContextRunner tls() {
        return runner.withPropertyValues("spring.data.redis.ssl.enabled=true",
                "spring.data.redis.ssl.bundle=redis",
                "spring.ssl.bundle.pem.redis.truststore.certificate=classpath:redis/ca.pem",
                "spring.ssl.bundle.pem.redis.options.enabled-protocols=TLSv1.2");
    }

    @Test
    void legacyHostPortAndSerializersRemainUnchanged() {
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            var factory = context.getBean(LettuceConnectionFactory.class);
            assertThat(factory.getHostName()).isEqualTo("legacy-redis");
            assertThat(factory.getPort()).isEqualTo(6380);
            assertThat(factory.getStandaloneConfiguration().getPassword().isPresent()).isFalse();
            assertThat(factory.getClientConfiguration().isUseSsl()).isFalse();
            assertThat(factory.getClientConfiguration().getVerifyMode()).isEqualTo(SslVerifyMode.FULL);
            var template = context.getBean("redisTemplate", RedisTemplate.class);
            assertThat(template.getKeySerializer()).isInstanceOf(StringRedisSerializer.class);
            assertThat(template.getValueSerializer()).isInstanceOf(GenericJackson2JsonRedisSerializer.class);
        });
    }

    @Test
    void propagatesStandardRedisPassword() {
        runner.withPropertyValues("spring.data.redis.password=test-only-secret").run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context.getBean(LettuceConnectionFactory.class).getStandaloneConfiguration()
                    .getPassword().get()).containsExactly("test-only-secret".toCharArray());
        });
    }

    @Test
    void fullVerificationAndSslBundleAreAppliedByDefault() {
        tls().run(context -> {
            assertThat(context).hasNotFailed();
            var config = context.getBean(LettuceConnectionFactory.class).getClientConfiguration();
            assertThat(config.isUseSsl()).isTrue();
            assertThat(config.getVerifyMode()).isEqualTo(SslVerifyMode.FULL);
            assertThat(config.getClientOptions().orElseThrow().getSslOptions().getProtocols())
                    .containsExactly("TLSv1.2");
        });
    }

    @Test
    void caVerificationRetainsBundleAndCertificateValidation() {
        tls().withPropertyValues("emr.redis.ssl.verify-mode=CA").run(context -> {
            assertThat(context).hasNotFailed();
            var config = context.getBean(LettuceConnectionFactory.class).getClientConfiguration();
            assertThat(config.isUseSsl()).isTrue();
            assertThat(config.getVerifyMode()).isEqualTo(SslVerifyMode.CA);
            assertThat(config.getClientOptions().orElseThrow().getSslOptions().getProtocols())
                    .containsExactly("TLSv1.2");
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"NONE", "typo", ""})
    void invalidVerificationModeFailsStartup(String mode) {
        runner.withPropertyValues("emr.redis.ssl.verify-mode=" + mode)
                .run(context -> assertThat(context).hasFailed());
    }

    @Test
    void caWithoutTlsFailsStartup() {
        runner.withPropertyValues("emr.redis.ssl.verify-mode=CA")
                .run(context -> assertThat(context).hasFailed());
    }

    @Test
    void caWithoutBundleFailsStartup() {
        runner.withPropertyValues("emr.redis.ssl.verify-mode=CA", "spring.data.redis.ssl.enabled=true")
                .run(context -> assertThat(context).hasFailed());
    }

    @Test
    void caWithUnknownBundleFailsStartup() {
        runner.withPropertyValues("emr.redis.ssl.verify-mode=CA", "spring.data.redis.ssl.enabled=true",
                        "spring.data.redis.ssl.bundle=missing")
                .run(context -> assertThat(context).hasFailed());
    }

    @Test
    void caWithMissingCertificateFailsStartup() {
        tls().withPropertyValues("emr.redis.ssl.verify-mode=CA",
                        "spring.ssl.bundle.pem.redis.truststore.certificate=classpath:redis/missing.pem")
                .run(context -> assertThat(context).hasFailed());
    }

    @Test
    void caWithBundleWithoutTrustStoreFailsStartup() {
        runner.withPropertyValues("emr.redis.ssl.verify-mode=CA", "spring.data.redis.ssl.enabled=true",
                        "spring.data.redis.ssl.bundle=redis", "spring.ssl.bundle.pem.redis.protocol=TLS")
                .run(context -> assertThat(context).hasFailed());
    }

    @Test
    void effectiveCaTlsOptionsAcceptTrustedCertificate() {
        tls().withPropertyValues("emr.redis.ssl.verify-mode=CA",
                "spring.ssl.bundle.pem.redis.truststore.certificate=classpath:redis/server.pem")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    handshake(context.getBean(LettuceConnectionFactory.class));
                });
    }

    @Test
    void effectiveCaTlsOptionsRejectUnrelatedCertificate() {
        tls().withPropertyValues("emr.redis.ssl.verify-mode=CA").run(context -> {
            assertThat(context).hasNotFailed();
            assertThatThrownBy(() -> handshake(context.getBean(LettuceConnectionFactory.class)))
                    .isInstanceOf(javax.net.ssl.SSLHandshakeException.class);
        });
    }

    // Exercise the actual trust managers carried by Lettuce's effective SslOptions, without Redis or a DB.
    private void handshake(LettuceConnectionFactory factory) throws Exception {
        var keys = java.security.KeyStore.getInstance("PKCS12");
        try (var input = getClass().getResourceAsStream("/redis/server.p12")) {
            keys.load(input, "test-only-password".toCharArray());
        }
        var keyManagers = javax.net.ssl.KeyManagerFactory.getInstance(
                javax.net.ssl.KeyManagerFactory.getDefaultAlgorithm());
        keyManagers.init(keys, "test-only-password".toCharArray());
        var serverContext = javax.net.ssl.SSLContext.getInstance("TLS");
        serverContext.init(keyManagers.getKeyManagers(), null, null);
        var options = factory.getClientConfiguration().getClientOptions().orElseThrow().getSslOptions();
        var clientContext = (io.netty.handler.ssl.JdkSslContext) options.createSslContextBuilder()
                .sslProvider(io.netty.handler.ssl.SslProvider.JDK).build();
        try (var listener = (javax.net.ssl.SSLServerSocket) serverContext.getServerSocketFactory()
                .createServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress());
             var executor = java.util.concurrent.Executors.newSingleThreadExecutor()) {
            listener.setSoTimeout(5000);
            var server = executor.submit(() -> {
                try (var socket = (javax.net.ssl.SSLSocket) listener.accept()) {
                    socket.setSoTimeout(5000);
                    socket.startHandshake();
                } catch (java.io.IOException ignored) {
                    // Client-side exception below is the assertion target for rejected certificates.
                }
            });
            try (var socket = (javax.net.ssl.SSLSocket) clientContext.context().getSocketFactory()
                    .createSocket(java.net.InetAddress.getLoopbackAddress(), listener.getLocalPort())) {
                socket.setSoTimeout(5000);
                socket.startHandshake();
            } finally {
                server.get(10, java.util.concurrent.TimeUnit.SECONDS);
            }
        }
    }
}
