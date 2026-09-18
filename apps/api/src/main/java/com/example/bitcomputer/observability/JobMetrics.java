package com.example.bitcomputer.observability;

import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.metrics.DoubleHistogram;
import io.opentelemetry.api.metrics.LongCounter;
import io.opentelemetry.api.metrics.Meter;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 비동기 job(처방 검증·진단서)의 처리시간과 재전달·중복을 메트릭으로 남긴다.
 *
 * <ul>
 *   <li>{@link BusinessSpan} 처럼 전역 OTel API 만 쓴다. Java agent 가 있으면 OTLP 로 나가고,
 *       없으면(compose·DR·테스트) no-op 이다.</li>
 *   <li>속성은 job 종류와 결과뿐이다. jobId·환자 식별자는 넣지 않는다(카디널리티·PHI).</li>
 *   <li>처리시간은 job 행의 시각 차이다. 세 시각 모두 Asia/Seoul 벽시계라 차이는 시간대와 무관하다.</li>
 * </ul>
 */
public final class JobMetrics {
    static final String SCOPE = "bitcomputer.jobs";
    /** 작업은 수 초에서 수 분이다. 에이전트 기본 버킷(최대 10s)으로는 p95 가 잘린다. */
    static final List<Double> DURATION_BUCKETS =
            List.of(0.5, 1.0, 2.0, 5.0, 10.0, 20.0, 30.0, 60.0, 120.0, 300.0, 600.0, 1200.0);

    private static final AttributeKey<String> JOB_TYPE = AttributeKey.stringKey("job_type");
    private static final AttributeKey<String> OUTCOME = AttributeKey.stringKey("outcome");
    private static final AttributeKey<String> PHASE = AttributeKey.stringKey("phase");
    private static final AttributeKey<String> REASON = AttributeKey.stringKey("reason");

    private JobMetrics() {}

    /**
     * job 이 처음 종료 상태(done·failed·timeout)가 될 때 한 번 부른다.
     * 시작 시각이 없으면(RUNNING 없이 끝남) 대기·실행 구간은 건너뛰고 전체만 남긴다.
     */
    public static void completed(String jobType, String outcome,
                                 LocalDateTime createdAt, LocalDateTime startedAt, LocalDateTime completedAt) {
        DoubleHistogram histogram = meter().histogramBuilder("emr.async_job.duration")
                .setUnit("s")
                .setDescription("비동기 job 처리시간(queue_wait: 생성→시작, run: 시작→종료, total: 생성→종료)")
                .setExplicitBucketBoundariesAdvice(DURATION_BUCKETS)
                .build();
        record(histogram, jobType, outcome, "queue_wait", createdAt, startedAt);
        record(histogram, jobType, outcome, "run", startedAt, completedAt);
        record(histogram, jobType, outcome, "total", createdAt, completedAt);
    }

    /** 워커가 브로커 재전달(redelivered)로 받은 요청. RUNNING 메시지의 redelivered 필드로 안다. */
    public static void redelivered(String jobType) {
        counter("emr.async_job.redelivered", "브로커가 다시 보낸 job 요청 수")
                .add(1, Attributes.of(JOB_TYPE, jobType));
    }

    /** 결과 메시지를 반영하지 않고 버림 = 중복·늦은 결과·모르는 job·계약 밖 status. */
    public static void resultIgnored(String jobType, String reason) {
        counter("emr.async_job.result_ignored", "반영하지 않고 버린 결과 메시지 수")
                .add(1, Attributes.of(JOB_TYPE, jobType, REASON, reason));
    }

    /** 요청 발행 결과. job 저장과 발행이 한 트랜잭션이 아니라 failed 는 PENDING 잔류로 이어진다. */
    public static void publish(String jobType, String outcome) {
        counter("emr.async_job.publish", "job 요청 발행 수")
                .add(1, Attributes.of(JOB_TYPE, jobType, OUTCOME, outcome));
    }

    private static void record(DoubleHistogram histogram, String jobType, String outcome, String phase,
                               LocalDateTime from, LocalDateTime to) {
        if (from == null || to == null) {
            return;
        }
        double seconds = Duration.between(from, to).toMillis() / 1000.0;
        if (seconds < 0) {
            return;
        }
        histogram.record(seconds, Attributes.of(JOB_TYPE, jobType, OUTCOME, outcome, PHASE, phase));
    }

    private static LongCounter counter(String name, String description) {
        return meter().counterBuilder(name).setUnit("{message}").setDescription(description).build();
    }

    /** 매번 전역에서 꺼낸다. 클래스 로딩 시점에 잡으면 테스트가 바꾼 전역을 보지 못한다. */
    private static Meter meter() {
        return GlobalOpenTelemetry.getMeter(SCOPE);
    }
}
