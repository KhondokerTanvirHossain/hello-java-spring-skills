package com.elioo.appointment.integration.telemetry;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;

import io.opentelemetry.context.Context;
import io.opentelemetry.sdk.trace.ReadWriteSpan;
import io.opentelemetry.sdk.trace.ReadableSpan;
import io.opentelemetry.sdk.trace.SpanProcessor;
import io.opentelemetry.sdk.trace.data.SpanData;

/**
 * Keeps every span the service finishes, so a test can read the attributes it carries (GUIDE §7).
 * Boot adds a {@link SpanProcessor} bean to its tracer provider; the processor sees a span the
 * moment it ends, with no export delay. Import {@link Config} on the test class and autowire
 * {@link Recorder}. Spans pile up for the life of the cached context: filter by trace id.
 */
public final class RecordingSpans {

    private RecordingSpans() {
    }

    /** The finished spans, in the order they ended. */
    public static final class Recorder implements SpanProcessor {

        private final List<SpanData> finished = new CopyOnWriteArrayList<>();

        @Override
        public void onStart(Context parentContext, ReadWriteSpan span) {
            // only finished spans matter
        }

        @Override
        public boolean isStartRequired() {
            return false;
        }

        @Override
        public void onEnd(ReadableSpan span) {
            finished.add(span.toSpanData());
        }

        @Override
        public boolean isEndRequired() {
            return true;
        }

        /** A snapshot of the finished spans of one trace. */
        public List<SpanData> ofTrace(String traceId) {
            return finished.stream().filter(span -> traceId.equals(span.getTraceId())).toList();
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    public static class Config {

        @Bean
        Recorder recordingSpanProcessor() {
            return new Recorder();
        }
    }
}
