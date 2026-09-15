FROM eclipse-temurin:23-jdk AS build

WORKDIR /workspace
COPY gradlew settings.gradle build.gradle ./
COPY gradle ./gradle
# build.gradle 이 설정 단계에서 읽는다. gradlew 를 부르기 전에 있어야 한다.
COPY observability ./observability
COPY src ./src

# otelAgent 는 observability/versions.json 의 주소에서 에이전트를 받아 sha256 을 대조한다.
# 틀리면 빌드가 여기서 멈춘다.
RUN chmod +x ./gradlew && ./gradlew bootJar otelAgent --no-daemon

FROM eclipse-temurin:23-jre

WORKDIR /app
RUN apt-get update && apt-get install -y --no-install-recommends curl \
    && rm -rf /var/lib/apt/lists/*
COPY --from=build /workspace/build/libs/*.jar /app/app.jar
# OTel 자바 에이전트. **이미지에 들어 있기만 해서는 꺼진 상태다.** 붙이는 것은 배포가
# JAVA_TOOL_OPTIONS=-javaagent:/opt/otel/opentelemetry-javaagent.jar 로 정한다.
# compose·DR 은 그 값을 주지 않으므로 지금과 똑같이 뜬다.
COPY --from=build /workspace/build/otel/opentelemetry-javaagent.jar /opt/otel/opentelemetry-javaagent.jar

EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
