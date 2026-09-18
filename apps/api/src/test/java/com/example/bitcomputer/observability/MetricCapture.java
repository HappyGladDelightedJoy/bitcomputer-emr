package com.example.bitcomputer.observability;

import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.metrics.DoubleCounterBuilder;
import io.opentelemetry.api.metrics.DoubleGaugeBuilder;
import io.opentelemetry.api.metrics.DoubleHistogram;
import io.opentelemetry.api.metrics.DoubleHistogramBuilder;
import io.opentelemetry.api.metrics.LongCounter;
import io.opentelemetry.api.metrics.LongCounterBuilder;
import io.opentelemetry.api.metrics.LongHistogramBuilder;
import io.opentelemetry.api.metrics.LongUpDownCounterBuilder;
import io.opentelemetry.api.metrics.Meter;
import io.opentelemetry.api.metrics.MeterBuilder;
import io.opentelemetry.api.metrics.MeterProvider;
import io.opentelemetry.api.metrics.ObservableLongCounter;
import io.opentelemetry.api.metrics.ObservableLongMeasurement;
import io.opentelemetry.api.trace.TracerProvider;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.propagation.ContextPropagators;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * 테스트 동안만 GlobalOpenTelemetry 에 기록용 Meter 를 단다. 앱은 OTel API 만 가진다
 * (SDK 가 클래스패스에 있으면 안 된다 - BusinessSpanTest·ObservabilityVersionsTest 가드).
 * 그래서 {@link RecordingSpan} 처럼 API 인터페이스를 직접 구현한 가짜로 기록한다.
 * long 카운터와 double 히스토그램만 기록하고, 쓰지 않는 계기는 no-op Meter 에 맡긴다.
 * try-with-resources 로 쓰고, 닫으면 전역 상태를 다시 비운다.
 */
public final class MetricCapture implements AutoCloseable {
    private final Map<String, List<Recorded>> recordings = new ConcurrentHashMap<>();
    private final Map<String, List<Double>> boundaries = new ConcurrentHashMap<>();
    private final Meter noop = OpenTelemetry.noop().getMeter("noop");

    private record Recorded(double value, Attributes attributes) {}

    public MetricCapture() {
        GlobalOpenTelemetry.resetForTest();
        MeterProvider provider = name -> new MeterBuilder() {
            @Override public MeterBuilder setSchemaUrl(String schemaUrl) { return this; }
            @Override public MeterBuilder setInstrumentationVersion(String version) { return this; }
            @Override public Meter build() { return new RecordingMeter(); }
        };
        GlobalOpenTelemetry.set(new OpenTelemetry() {
            @Override public TracerProvider getTracerProvider() { return TracerProvider.noop(); }
            @Override public MeterProvider getMeterProvider() { return provider; }
            @Override public ContextPropagators getPropagators() { return ContextPropagators.noop(); }
        });
    }

    /** 카운터 합. 같은 속성 집합으로 더한 값만 센다. */
    public long sum(String metric, Attributes attributes) {
        return Math.round(recorded(metric, attributes).stream().mapToDouble(Double::doubleValue).sum());
    }

    /** 이 속성 집합으로 기록된 값들(기록 순서). 없으면 빈 목록. */
    public List<Double> recorded(String metric, Attributes attributes) {
        return recordings.getOrDefault(metric, List.of()).stream()
                .filter(r -> r.attributes().equals(attributes))
                .map(Recorded::value)
                .toList();
    }

    /** 히스토그램에 advice 로 준 버킷 경계. 없으면 빈 목록. */
    public List<Double> boundaries(String metric) {
        return boundaries.getOrDefault(metric, List.of());
    }

    private void record(String metric, double value, Attributes attributes) {
        recordings.computeIfAbsent(metric, k -> Collections.synchronizedList(new ArrayList<>()))
                .add(new Recorded(value, attributes));
    }

    @Override
    public void close() {
        GlobalOpenTelemetry.resetForTest();
    }

    private final class RecordingMeter implements Meter {
        @Override
        public LongCounterBuilder counterBuilder(String name) {
            return new LongCounterBuilder() {
                @Override public LongCounterBuilder setDescription(String description) { return this; }
                @Override public LongCounterBuilder setUnit(String unit) { return this; }
                @Override public DoubleCounterBuilder ofDoubles() { return noop.counterBuilder(name).ofDoubles(); }
                @Override public LongCounter build() {
                    return new LongCounter() {
                        @Override public void add(long value) { record(name, value, Attributes.empty()); }
                        @Override public void add(long value, Attributes attributes) { record(name, value, attributes); }
                        @Override public void add(long value, Attributes attributes, Context context) { record(name, value, attributes); }
                    };
                }
                @Override public ObservableLongCounter buildWithCallback(Consumer<ObservableLongMeasurement> callback) {
                    return noop.counterBuilder(name).buildWithCallback(callback);
                }
            };
        }

        @Override
        public DoubleHistogramBuilder histogramBuilder(String name) {
            return new DoubleHistogramBuilder() {
                @Override public DoubleHistogramBuilder setDescription(String description) { return this; }
                @Override public DoubleHistogramBuilder setUnit(String unit) { return this; }
                @Override public DoubleHistogramBuilder setExplicitBucketBoundariesAdvice(List<Double> bucketBoundaries) {
                    boundaries.put(name, List.copyOf(bucketBoundaries));
                    return this;
                }
                @Override public LongHistogramBuilder ofLongs() { return noop.histogramBuilder(name).ofLongs(); }
                @Override public DoubleHistogram build() {
                    return new DoubleHistogram() {
                        @Override public void record(double value) { MetricCapture.this.record(name, value, Attributes.empty()); }
                        @Override public void record(double value, Attributes attributes) { MetricCapture.this.record(name, value, attributes); }
                        @Override public void record(double value, Attributes attributes, Context context) { MetricCapture.this.record(name, value, attributes); }
                    };
                }
            };
        }

        @Override public LongUpDownCounterBuilder upDownCounterBuilder(String name) { return noop.upDownCounterBuilder(name); }
        @Override public DoubleGaugeBuilder gaugeBuilder(String name) { return noop.gaugeBuilder(name); }
    }
}
