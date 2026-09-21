package com.example.bitcomputer.config;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.data.redis.RedisAutoConfiguration;
import org.springframework.boot.autoconfigure.ssl.SslAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Properties;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

class AppConfigTest {

    @Test
    void appliesConfiguredRedisTimeoutsToBootManagedFactory() {
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(SslAutoConfiguration.class, RedisAutoConfiguration.class))
                .withUserConfiguration(AppConfig.class)
                .withPropertyValues(
                        "spring.data.redis.host=localhost",
                        "spring.data.redis.port=6379",
                        "spring.data.redis.timeout=1500ms",
                        "spring.data.redis.connect-timeout=1200ms")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    LettuceConnectionFactory factory = context.getBean(LettuceConnectionFactory.class);

                    assertThat(factory.getClientConfiguration().getCommandTimeout())
                            .isEqualTo(Duration.ofMillis(1500));
                    assertThat(factory.getClientConfiguration().getClientOptions()).isPresent();
                    assertThat(factory.getClientConfiguration().getClientOptions().orElseThrow()
                            .getSocketOptions().getConnectTimeout())
                            .isEqualTo(Duration.ofMillis(1200));
                });
    }

    @Test
    void applicationPropertiesRedisTimeoutDefaultsStaySafelyShort() throws IOException {
        Path propertiesPath = Path.of("src/main/resources/application.properties");
        assertThat(Files.exists(propertiesPath))
                .as("실행 위치가 apps/api 모듈 루트가 아닌 듯하다: " + propertiesPath.toAbsolutePath())
                .isTrue();

        Properties props = new Properties();
        try (InputStream in = Files.newInputStream(propertiesPath)) {
            props.load(in);
        }

        assertThat(defaultMillisIn(props, "spring.data.redis.timeout"))
                .as("spring.data.redis.timeout 의 기본값이 5초 이하여야 한다")
                .isLessThanOrEqualTo(5000L);
        assertThat(defaultMillisIn(props, "spring.data.redis.connect-timeout"))
                .as("spring.data.redis.connect-timeout 의 기본값이 5초 이하여야 한다")
                .isLessThanOrEqualTo(5000L);
    }

    private static long defaultMillisIn(Properties props, String key) {
        String raw = props.getProperty(key);
        assertThat(raw).as(key + " 프로퍼티가 application.properties 에 있어야 한다").isNotNull();

        Matcher matcher = Pattern.compile(":(\\d+)\\}\\s*$").matcher(raw);
        assertThat(matcher.find())
                .as(key + " 값(" + raw + ")에서 ${VAR:기본값} 형태의 숫자 기본값을 찾지 못했다")
                .isTrue();
        return Long.parseLong(matcher.group(1));
    }
}
