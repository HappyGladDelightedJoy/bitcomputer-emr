package com.example.bitcomputer.config;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Constructor;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Properties;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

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
        AppConfig config = new AppConfig(5000, 180000, "localhost", 6379,
                Duration.ofMillis(1500), Duration.ofMillis(1200));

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
    void defaultTimeoutsAreFarShorterThanLettuceDefaults() throws NoSuchMethodException {
        // 생성자에 상수를 직접 넣던 예전 버전은 항진명제였다 - 누가 @Value 의 ":2000"
        // 기본값을 60000 으로 올려도 이 테스트는 여전히 초록이었다(생성자 인자로 2000 을
        // 직접 박아 넣고 그 값을 5초 이하인지 확인했을 뿐이라, 실제 기본값과는 무관했다).
        // 여기서는 생성자에 실제로 선언된 @Value 의 기본값 문자열을 리플렉션으로 읽어
        // 검증한다 - Spring 컨텍스트 없이도 기본값이 바뀌면 이 테스트가 그 값을 그대로
        // 따라가 잡아낸다.
        Constructor<AppConfig> constructor = AppConfig.class.getDeclaredConstructor(
                int.class, int.class, String.class, int.class, Duration.class, Duration.class);

        assertThat(declaredValueDefaultMillis(constructor, 4))
                .as("spring.data.redis.timeout 의 @Value 기본값이 5초 이하여야 한다")
                .isLessThanOrEqualTo(5000L);
        assertThat(declaredValueDefaultMillis(constructor, 5))
                .as("spring.data.redis.connect-timeout 의 @Value 기본값이 5초 이하여야 한다")
                .isLessThanOrEqualTo(5000L);
    }

    /** 생성자 파라미터에 붙은 {@code @Value("${...:숫자}")} 에서 콜론 뒤 기본값을 뽑는다. */
    private static long declaredValueDefaultMillis(Constructor<?> constructor, int paramIndex) {
        Value value = constructor.getParameters()[paramIndex].getAnnotation(Value.class);
        assertThat(value).as("파라미터 " + paramIndex + " 에 @Value 가 있어야 한다").isNotNull();

        Matcher matcher = Pattern.compile(":(\\d+)\\}\\s*$").matcher(value.value());
        assertThat(matcher.find())
                .as("@Value(\"" + value.value() + "\") 에서 ${VAR:기본값} 형태의 숫자 기본값을 찾지 못했다")
                .isTrue();
        return Long.parseLong(matcher.group(1));
    }

    @Test
    void applicationPropertiesRedisTimeoutDefaultsStaySafelyShort() throws IOException {
        // AppConfig 의 @Value 기본값과 별개로, 실제로 배포되는
        // apps/api/src/main/resources/application.properties 의 두 줄(환경변수가
        // 없을 때 쓰는 기본값)도 어떤 테스트도 읽지 않았다. 클래스패스로 읽으면
        // src/test/resources 의 동명 파일에 가려지므로, Gradle test 태스크의
        // 작업 디렉터리(모듈 루트)를 기준으로 실제 파일을 직접 읽는다.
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

    /** {@code ${ENV_VAR:1234}} 형태 값에서 콜론 뒤 기본값 숫자를 뽑는다. */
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
