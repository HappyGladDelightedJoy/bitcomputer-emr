package com.example.bitcomputer.observability;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mysql.cj.conf.DefaultPropertySet;
import com.mysql.cj.conf.PropertyDefinitions;
import com.mysql.cj.conf.PropertyKey;
import com.zaxxer.hikari.HikariConfig;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.core.env.PropertiesPropertySource;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Properties;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * OTel 자바 에이전트를 고정한 파일 셋이 서로 어긋나지 않는지 본다.
 *
 * <p>버전·주소·sha256 은 {@code apps/api/observability/versions.json} 한 곳에만 있고,
 * {@code build.gradle} 이 그 파일을 읽어 에이전트를 받고 {@code Dockerfile} 이 받은 jar 를
 * 이미지에 넣는다. 셋 중 하나만 바뀌면 빌드는 통과하는데 이미지에 에이전트가 없거나,
 * 앱의 opentelemetry-api 가 에이전트보다 새것이 되어 속성이 조용히 사라진다.
 *
 * <p>에이전트를 실제로 받는 검사는 {@code ./gradlew otelAgent} 가 한다. 여기서는 인터넷 없이
 * 도는 정적 검사만 둔다 - 테스트가 매번 25MB 를 받게 할 수는 없다.
 */
class ObservabilityVersionsTest {

    private static final String SEMVER = "^\\d+\\.\\d+\\.\\d+$";

    @Test
    @DisplayName("versions.json 의 에이전트 항목이 형식에 맞고 주소가 버전과 같다")
    void versionsFileIsWellFormed() throws IOException {
        Path versions = repoRoot().resolve("apps/api/observability/versions.json");
        JsonNode agent = new ObjectMapper()
                .readTree(Files.readString(versions, StandardCharsets.UTF_8))
                .path("opentelemetry-javaagent");

        assertThat(agent.isObject())
                .as("build.gradle 이 읽는 opentelemetry-javaagent 항목이 없다")
                .isTrue();

        String version = agent.path("version").asText();
        assertThat(version).matches(SEMVER);
        // 버전만 올리고 주소를 그대로 두면 옛 jar 를 새 버전 이름으로 받는다.
        assertThat(agent.path("url").asText())
                .isEqualTo("https://github.com/open-telemetry/opentelemetry-java-instrumentation/releases/download/v"
                        + version + "/opentelemetry-javaagent.jar");
        assertThat(agent.path("sha256").asText()).matches("^[0-9a-f]{64}$");
        assertThat(agent.path("opentelemetryJava").asText())
                .as("앱 opentelemetry-api 를 맞출 기준 버전이다")
                .matches(SEMVER);
    }

    @Test
    @DisplayName("Dockerfile 이 에이전트를 받아 이미지의 정해진 경로에 넣는다")
    void dockerfileShipsTheAgent() throws IOException {
        String dockerfile = Files.readString(repoRoot().resolve("apps/api/Dockerfile"), StandardCharsets.UTF_8);

        assertThat(dockerfile)
                .contains("otelAgent")
                // build.gradle 이 설정 단계에서 읽으므로 빌드 단계에 복사돼 있어야 한다.
                .contains("COPY observability ./observability")
                .contains("build/otel/opentelemetry-javaagent.jar")
                // gitops 차트의 JAVA_TOOL_OPTIONS 가 이 경로를 가리킨다.
                .contains("/opt/otel/opentelemetry-javaagent.jar");
    }

    @Test
    @DisplayName("build.gradle 이 versions.json 으로 API 버전을 고정하고 SDK 는 넣지 않는다")
    void buildPinsApiToTheAgent() throws IOException {
        String build = Files.readString(repoRoot().resolve("apps/api/build.gradle"), StandardCharsets.UTF_8);

        assertThat(build)
                .contains("observability/versions.json")
                // Boot 를 올리면서 CVE 덮어쓰기와 함께 지우면 BOM 이 opentelemetry-context 를 끌어내린다.
                .contains("ext['opentelemetry.version']")
                .contains("tasks.register('otelAgent')");
        // SDK 가 들어오면 Boot 자동 설정이 에이전트와 별개인 두 번째 SDK 를 띄운다.
        assertThat(build).doesNotContain("opentelemetry-sdk");
    }

    @Test
    @DisplayName("OTel SDK 가 클래스패스에 없다")
    void otelSdkIsNotOnTheClasspath() {
        // build.gradle 문자열 검사만으로는 부족하다 - 다른 의존성이 SDK 를 추이적으로
        // 끌고 들어와도 선언은 깨끗해 보인다. 실제 클래스 로딩으로 확인한다.
        // (에이전트가 띄우는 SDK 와 앱이 띄우는 SDK 가 겹치면 지표가 둘로 갈린다.)
        for (String sdkClass : List.of(
                "io.opentelemetry.sdk.OpenTelemetrySdk",
                "io.opentelemetry.sdk.autoconfigure.AutoConfiguredOpenTelemetrySdk",
                "io.opentelemetry.sdk.metrics.SdkMeterProvider")) {
            assertThatThrownBy(() -> Class.forName(sdkClass))
                    .as("OTel SDK 클래스 %s 가 클래스패스에 있다", sdkClass)
                    .isInstanceOf(ClassNotFoundException.class);
        }
    }

    @Test
    @DisplayName("MySQL 드라이버 내장 OTel 추적을 모든 프로파일에서 끈다")
    void mysqlDriverTelemetryIsDisabled() throws IOException {
        Path resources = repoRoot().resolve("apps/api/src/main/resources");
        Properties base = new Properties();
        try (Reader reader = Files.newBufferedReader(resources.resolve("application.properties"), StandardCharsets.UTF_8)) {
            base.load(reader);
        }

        // Boot 바인딩이 키 대소문자를 그대로 Hikari 에 넘기는지까지 본다. Hikari 는 이 값을 드라이버 속성으로 준다.
        HikariConfig hikari = new Binder(ConfigurationPropertySources.from(
                new PropertiesPropertySource("application.properties", base)))
                .bind("spring.datasource.hikari", HikariConfig.class)
                .get();
        String value = hikari.getDataSourceProperties().getProperty(PropertyKey.openTelemetry.getKeyName());
        assertThat(value)
                .as("opentelemetry-api 가 클래스패스에 있어 기본값 PREFERRED 면 드라이버가 에이전트와 겹치는 스팬을 만든다")
                .isEqualTo("DISABLED");

        // 지금 해석된 Connector/J 가 이 이름과 값을 실제로 받는다. 드라이버를 올려 이름이 바뀌면 여기서 걸린다.
        Properties driverProperties = new Properties();
        driverProperties.setProperty(PropertyKey.openTelemetry.getKeyName(), value);
        DefaultPropertySet propertySet = new DefaultPropertySet();
        propertySet.initializeProperties(driverProperties);
        assertThat(propertySet.<PropertyDefinitions.OpenTelemetry>getEnumProperty(PropertyKey.openTelemetry).getValue())
                .isEqualTo(PropertyDefinitions.OpenTelemetry.DISABLED);

        // 프로파일 파일(docker·dr)이 값을 덮거나 URL 쿼리로 다시 켜지 않는다.
        List<Path> profiles;
        try (Stream<Path> files = Files.list(resources)) {
            profiles = files.filter(f -> f.getFileName().toString().matches("application-.+[.]properties")).toList();
        }
        assertThat(profiles).isNotEmpty();
        for (Path profile : profiles) {
            assertThat(Files.readString(profile, StandardCharsets.UTF_8))
                    .as(profile.getFileName().toString())
                    .doesNotContainIgnoringCase("openTelemetry");
        }
    }

    private static Path repoRoot() {
        Path dir = Paths.get("").toAbsolutePath();
        while (dir != null && !Files.exists(dir.resolve("infra/docker-compose.yml"))) {
            dir = dir.getParent();
        }
        if (dir == null) {
            throw new IllegalStateException("저장소 루트를 찾지 못했다");
        }
        return dir;
    }
}
