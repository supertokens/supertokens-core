/*
 *    Copyright (c) 2025, VRAI Labs and/or its affiliates. All rights reserved.
 *
 *    This software is licensed under the Apache License, Version 2.0 (the
 *    "License") as published by the Apache Software Foundation.
 *
 *    You may not use this file except in compliance with the License. You may
 *    obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 *
 *    Unless required by applicable law or agreed to in writing, software
 *    distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
 *    WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the
 *    License for the specific language governing permissions and limitations
 *    under the License.
 */

package io.supertokens.test;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.propagation.ContextPropagators;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.logs.SdkLoggerProvider;
import io.opentelemetry.sdk.metrics.InstrumentType;
import io.opentelemetry.sdk.metrics.SdkMeterProvider;
import io.opentelemetry.sdk.metrics.data.AggregationTemporality;
import io.opentelemetry.sdk.metrics.data.HistogramPointData;
import io.opentelemetry.sdk.metrics.data.LongPointData;
import io.opentelemetry.sdk.metrics.data.MetricData;
import io.opentelemetry.sdk.metrics.export.MetricExporter;
import io.opentelemetry.sdk.metrics.export.PeriodicMetricReader;
import io.opentelemetry.sdk.resources.Resource;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.EventData;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import io.opentelemetry.semconv.DbAttributes;
import io.opentelemetry.semconv.ErrorAttributes;
import io.supertokens.pluginInterface.opentelemetry.ConnectionPoolMetricsRecorder;
import io.supertokens.pluginInterface.opentelemetry.ConnectionPoolMetricsSupplier;
import io.supertokens.pluginInterface.opentelemetry.DbSpan;
import io.supertokens.telemetry.TelemetryProvider;
import org.junit.Test;

import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static io.opentelemetry.semconv.ServiceAttributes.SERVICE_NAME;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

/**
 * Pure unit test for {@link TelemetryProvider}'s OpenTelemetry DB span / metric surface. No
 * database, server or network is involved: each test wires an isolated in-memory SDK
 * (collecting {@link SpanExporter} + {@link MetricExporter}) into the provider via its
 * test-only constructor and asserts on what the provider emits.
 */
public class TelemetryProviderOtelTest {

    private static final AttributeKey<String> POOL_NAME_KEY =
            AttributeKey.stringKey("db.client.connection.pool.name");
    private static final AttributeKey<String> CONNECTION_STATE_KEY =
            AttributeKey.stringKey("db.client.connection.state");

    private static final List<Double> EXPECTED_BUCKETS_SECONDS =
            List.of(0.001, 0.005, 0.01, 0.025, 0.05, 0.1, 0.25, 0.5, 1.0, 2.5, 5.0, 10.0);

    /** Collects every exported batch of spans in memory. */
    private static final class ListSpanExporter implements SpanExporter {
        final List<SpanData> spans = new CopyOnWriteArrayList<>();

        @Override
        public CompletableResultCode export(Collection<SpanData> spans) {
            this.spans.addAll(spans);
            return CompletableResultCode.ofSuccess();
        }

        @Override
        public CompletableResultCode flush() {
            return CompletableResultCode.ofSuccess();
        }

        @Override
        public CompletableResultCode shutdown() {
            return CompletableResultCode.ofSuccess();
        }
    }

    /** Collects every exported batch of metrics in memory. */
    private static final class ListMetricExporter implements MetricExporter {
        final List<MetricData> metrics = new CopyOnWriteArrayList<>();

        @Override
        public CompletableResultCode export(Collection<MetricData> metrics) {
            this.metrics.addAll(metrics);
            return CompletableResultCode.ofSuccess();
        }

        @Override
        public CompletableResultCode flush() {
            return CompletableResultCode.ofSuccess();
        }

        @Override
        public CompletableResultCode shutdown() {
            return CompletableResultCode.ofSuccess();
        }

        @Override
        public AggregationTemporality getAggregationTemporality(InstrumentType instrumentType) {
            return AggregationTemporality.CUMULATIVE;
        }
    }

    /**
     * An isolated SDK + provider wired to the in-memory exporters. Closed via try-with-resources;
     * the global instance is never touched, so tests cannot leak state into each other.
     */
    private static final class Harness implements AutoCloseable {
        final ListSpanExporter spanExporter = new ListSpanExporter();
        final ListMetricExporter metricExporter = new ListMetricExporter();
        final PeriodicMetricReader metricReader;
        final OpenTelemetrySdk sdk;
        final TelemetryProvider provider;

        Harness(boolean externalAgentActive) {
            Resource resource = Resource.getDefault().toBuilder()
                    .put(SERVICE_NAME, "supertokens-core-test")
                    .build();
            this.metricReader = PeriodicMetricReader.builder(metricExporter)
                    .setInterval(1, TimeUnit.HOURS) // only export on explicit forceFlush
                    .build();
            SdkTracerProvider tracerProvider = SdkTracerProvider.builder()
                    .setResource(resource)
                    .addSpanProcessor(SimpleSpanProcessor.create(spanExporter))
                    .build();
            SdkMeterProvider meterProvider = SdkMeterProvider.builder()
                    .setResource(resource)
                    .registerMetricReader(metricReader)
                    .build();
            this.sdk = OpenTelemetrySdk.builder()
                    .setTracerProvider(tracerProvider)
                    .setMeterProvider(meterProvider)
                    .setLoggerProvider(SdkLoggerProvider.builder().build())
                    .setPropagators(ContextPropagators.create(W3CTraceContextPropagator.getInstance()))
                    .build();
            this.provider = new TelemetryProvider(sdk, externalAgentActive);
        }

        void flushMetrics() {
            metricReader.forceFlush().join(10, TimeUnit.SECONDS);
        }

        @Override
        public void close() {
            sdk.close();
        }
    }

    private static ConnectionPoolMetricsSupplier poolSupplier() {
        return new ConnectionPoolMetricsSupplier() {
            @Override
            public int getActiveConnections() {
                return 5;
            }

            @Override
            public int getIdleConnections() {
                return 3;
            }

            @Override
            public int getTotalConnections() {
                return 8;
            }

            @Override
            public int getPendingThreads() {
                return 1;
            }

            @Override
            public int getMaxConnections() {
                return 20;
            }

            @Override
            public int getMinConnections() {
                return 2;
            }
        };
    }

    private static MetricData findMetric(Collection<MetricData> metrics, String name) {
        return metrics.stream().filter(metric -> metric.getName().equals(name)).findFirst().orElse(null);
    }

    @Test
    public void testStartDbSpanKindAttributesAndError() {
        // Without an external agent, a logical query span must be CLIENT (it is the only DB
        // span, so it becomes the DB dependency edge in service maps).
        try (Harness harness = new Harness(false)) {
            DbSpan span = harness.provider.startDbSpan("SELECT users", "postgresql", "st_db", "SELECT",
                    "users", "SELECT * FROM users LIMIT 1", "pool-a", false);
            assertNotNull(span);
            span.setAttribute("app.custom_key", "custom-value");
            span.setAttribute("app.custom_count", 3L);
            // Driver messages can carry bound values (pgjdbc includes the server Detail, e.g. the
            // duplicate key), so none of the message may reach the exported span.
            span.recordError("40001", new RuntimeException(
                    "could not serialize access Detail: Key (email)=(victim@example.com)"));
            span.close();
            span.close(); // idempotent

            assertEquals(1, harness.spanExporter.spans.size());
            SpanData spanData = harness.spanExporter.spans.get(0);
            assertEquals("SELECT users", spanData.getName());
            assertEquals(SpanKind.CLIENT, spanData.getKind());

            Attributes attrs = spanData.getAttributes();
            assertEquals("postgresql", attrs.get(DbAttributes.DB_SYSTEM_NAME));
            assertEquals("st_db", attrs.get(DbAttributes.DB_NAMESPACE));
            assertEquals("SELECT", attrs.get(DbAttributes.DB_OPERATION_NAME));
            assertEquals("users", attrs.get(DbAttributes.DB_COLLECTION_NAME));
            assertEquals("SELECT * FROM users LIMIT 1", attrs.get(DbAttributes.DB_QUERY_SUMMARY));
            assertEquals("pool-a", attrs.get(POOL_NAME_KEY));
            assertEquals("custom-value", attrs.get(AttributeKey.stringKey("app.custom_key")));
            assertEquals((Long) 3L, attrs.get(AttributeKey.longKey("app.custom_count")));

            assertEquals(StatusCode.ERROR, spanData.getStatus().getStatusCode());
            assertEquals("java.lang.RuntimeException", spanData.getStatus().getDescription());
            assertEquals("40001", attrs.get(DbAttributes.DB_RESPONSE_STATUS_CODE));
            assertEquals("40001", attrs.get(ErrorAttributes.ERROR_TYPE));
            assertEquals(1, spanData.getEvents().size());
            EventData exceptionEvent = spanData.getEvents().get(0);
            assertEquals("exception", exceptionEvent.getName());
            assertEquals(Attributes.of(AttributeKey.stringKey("exception.type"), "java.lang.RuntimeException"),
                    exceptionEvent.getAttributes());
            assertFalse(spanData.toString().contains("victim@example.com"));
        }

        // A transaction span is INTERNAL even without an agent.
        try (Harness harness = new Harness(false)) {
            DbSpan span = harness.provider.startDbSpan("ST transaction", "postgresql", "st_db", null, null,
                    null, "pool-a", true);
            span.close();
            assertEquals(1, harness.spanExporter.spans.size());
            assertEquals(SpanKind.INTERNAL, harness.spanExporter.spans.get(0).getKind());
        }

        // With an external agent (--javaagent) active, logical spans nest as INTERNAL so they
        // do not fight with the agent's JDBC CLIENT spans over the dependency edge.
        try (Harness harness = new Harness(true)) {
            DbSpan span = harness.provider.startDbSpan("SELECT users", "postgresql", "st_db", "SELECT",
                    "users", "SELECT * FROM users LIMIT 1", "pool-a", false);
            assertNotNull(span);
            span.close();
            assertEquals(1, harness.spanExporter.spans.size());
            assertEquals(SpanKind.INTERNAL, harness.spanExporter.spans.get(0).getKind());
        }
    }

    @Test
    public void testRecordDbMetrics() {
        try (Harness harness = new Harness(false)) {
            harness.provider.recordDbOperationDuration("postgresql", "st_db", "SELECT", "users", null,
                    "pool-a", "40001", 0.123);
            harness.provider.recordDbTransaction("postgresql", "pool-a", "REPEATABLE READ", "committed", 3, 0.5);
            harness.provider.recordDbTransactionRetry("postgresql", "pool-a", "serialization_failure");
            harness.flushMetrics();

            MetricData opDuration = findMetric(harness.metricExporter.metrics, "db.client.operation.duration");
            assertNotNull(opDuration);
            assertEquals("s", opDuration.getUnit());
            assertEquals("Duration of database client operations.", opDuration.getDescription());
            HistogramPointData opPoint = opDuration.getHistogramData().getPoints().iterator().next();
            assertEquals(0.123, opPoint.getSum(), 1e-9);
            assertEquals(EXPECTED_BUCKETS_SECONDS, opPoint.getBoundaries());
            Attributes opAttrs = opPoint.getAttributes();
            assertEquals("postgresql", opAttrs.get(DbAttributes.DB_SYSTEM_NAME));
            assertEquals("st_db", opAttrs.get(DbAttributes.DB_NAMESPACE));
            assertEquals("SELECT", opAttrs.get(DbAttributes.DB_OPERATION_NAME));
            assertEquals("users", opAttrs.get(DbAttributes.DB_COLLECTION_NAME));
            assertEquals("pool-a", opAttrs.get(POOL_NAME_KEY));
            assertEquals("40001", opAttrs.get(DbAttributes.DB_RESPONSE_STATUS_CODE));
            assertEquals("40001", opAttrs.get(ErrorAttributes.ERROR_TYPE));
            assertNull(opAttrs.get(DbAttributes.DB_QUERY_SUMMARY)); // null -> omitted

            MetricData txDuration = findMetric(harness.metricExporter.metrics, "supertokens.db.transaction.duration");
            assertNotNull(txDuration);
            assertEquals("s", txDuration.getUnit());
            HistogramPointData txPoint = txDuration.getHistogramData().getPoints().iterator().next();
            assertEquals(0.5, txPoint.getSum(), 1e-9);
            Attributes txAttrs = txPoint.getAttributes();
            assertEquals("postgresql", txAttrs.get(DbAttributes.DB_SYSTEM_NAME));
            assertEquals("pool-a", txAttrs.get(POOL_NAME_KEY));
            assertEquals("REPEATABLE READ", txAttrs.get(AttributeKey.stringKey("db.transaction.isolation")));
            assertEquals("committed", txAttrs.get(AttributeKey.stringKey("db.transaction.outcome")));
            assertEquals(Boolean.TRUE, txAttrs.get(AttributeKey.booleanKey("db.transaction.retried")));

            MetricData retries = findMetric(harness.metricExporter.metrics, "supertokens.db.transaction.retries");
            assertNotNull(retries);
            assertEquals("{retry}", retries.getUnit());
            LongPointData retryPoint = retries.getLongSumData().getPoints().iterator().next();
            assertEquals(1, retryPoint.getValue());
            Attributes retryAttrs = retryPoint.getAttributes();
            assertEquals("postgresql", retryAttrs.get(DbAttributes.DB_SYSTEM_NAME));
            assertEquals("pool-a", retryAttrs.get(POOL_NAME_KEY));
            assertEquals("serialization_failure",
                    retryAttrs.get(AttributeKey.stringKey("db.transaction.retry.reason")));
        }
    }

    @Test
    public void testConnectionPoolMetricsRegisteredAndUnregistered() {
        AttributeKey<String> poolName = POOL_NAME_KEY;

        try (Harness harness = new Harness(false)) {
            ConnectionPoolMetricsRecorder recorder =
                    harness.provider.registerConnectionPoolMetrics("pool-a", poolSupplier());
            assertNotNull(recorder);
            assertNotSame(ConnectionPoolMetricsRecorder.NOOP, recorder);

            recorder.recordConnectionCreatedMillis(150);
            recorder.recordConnectionAcquiredNanos(2_000_000);
            recorder.recordConnectionUsageMillis(500);
            recorder.recordConnectionTimeout();
            harness.flushMetrics();

            // db.client.connection.count: one point per state, both tagged with the pool name
            MetricData count = findMetric(harness.metricExporter.metrics, "db.client.connection.count");
            assertNotNull(count);
            Map<Attributes, Long> countPoints = new HashMap<>();
            for (LongPointData point : count.getLongSumData().getPoints()) {
                countPoints.put(point.getAttributes(), point.getValue());
            }
            assertEquals(2, countPoints.size());
            assertEquals((Long) 5L, countPoints.get(Attributes.of(CONNECTION_STATE_KEY, "used", poolName, "pool-a")));
            assertEquals((Long) 3L, countPoints.get(Attributes.of(CONNECTION_STATE_KEY, "idle", poolName, "pool-a")));

            assertEquals((Long) 1L, singlePointValue(
                    findMetric(harness.metricExporter.metrics, "db.client.connection.pending_requests"), poolName));
            assertEquals((Long) 20L, singlePointValue(
                    findMetric(harness.metricExporter.metrics, "db.client.connection.max"), poolName));
            assertEquals((Long) 2L, singlePointValue(
                    findMetric(harness.metricExporter.metrics, "db.client.connection.idle.min"), poolName));

            MetricData waitTime = findMetric(harness.metricExporter.metrics, "db.client.connection.wait_time");
            assertNotNull(waitTime);
            assertEquals(2_000_000 / 1_000_000_000.0,
                    waitTime.getHistogramData().getPoints().iterator().next().getSum(), 1e-9);
            assertEquals("pool-a", waitTime.getHistogramData().getPoints().iterator().next().getAttributes().get(poolName));

            MetricData useTime = findMetric(harness.metricExporter.metrics, "db.client.connection.use_time");
            assertNotNull(useTime);
            assertEquals(0.5, useTime.getHistogramData().getPoints().iterator().next().getSum(), 1e-9);

            MetricData createTime = findMetric(harness.metricExporter.metrics, "db.client.connection.create_time");
            assertNotNull(createTime);
            assertEquals(0.15, createTime.getHistogramData().getPoints().iterator().next().getSum(), 1e-9);

            assertEquals((Long) 1L, singlePointValue(
                    findMetric(harness.metricExporter.metrics, "db.client.connection.timeouts"), poolName));

            // Closing the recorder must unregister the pool's gauges; idempotent.
            recorder.close();
            recorder.close();
            recorder.recordConnectionTimeout(); // after close: no-op, must not throw
            harness.metricExporter.metrics.clear();
            harness.flushMetrics();

            assertNull(findMetric(harness.metricExporter.metrics, "db.client.connection.count"));
            assertNull(findMetric(harness.metricExporter.metrics, "db.client.connection.pending_requests"));
            assertNull(findMetric(harness.metricExporter.metrics, "db.client.connection.max"));
            assertNull(findMetric(harness.metricExporter.metrics, "db.client.connection.idle.min"));
        }

        // With an external agent active, the agent's own instrumentation already emits
        // db.client.connection.* metrics, so registration must return the NOOP recorder.
        try (Harness harness = new Harness(true)) {
            assertSame(ConnectionPoolMetricsRecorder.NOOP,
                    harness.provider.registerConnectionPoolMetrics("pool-b", poolSupplier()));
        }
    }

    @Test
    public void testNoopBehaviourWithoutOpenTelemetry() {
        TelemetryProvider provider = new TelemetryProvider(null, false);
        assertSame(DbSpan.NOOP, provider.startDbSpan("SELECT users", "postgresql", "st_db", "SELECT",
                "users", null, "pool-a", false));
        assertSame(ConnectionPoolMetricsRecorder.NOOP,
                provider.registerConnectionPoolMetrics("pool-a", poolSupplier()));
        // all of these must be silent no-ops, not NPEs
        provider.recordDbOperationDuration("postgresql", "st_db", "SELECT", "users", null, "pool-a", "40001", 0.5);
        provider.recordDbTransaction("postgresql", "pool-a", "REPEATABLE READ", "committed", 1, 1.0);
        provider.recordDbTransactionRetry("postgresql", "pool-a", "serialization_failure");
        DbSpan.NOOP.setAttribute("key", "value");
        DbSpan.NOOP.setAttribute("key", 1L);
        DbSpan.NOOP.recordError("40001", new RuntimeException("boom"));
        DbSpan.NOOP.close();
    }

    @Test
    public void testMetricsExportEnvVars() {
        // OTEL_METRICS_EXPORTER=none switches the built-in metric export off, as it does for
        // the OTel autoconfigured SDK; anything else (or unset) keeps the OTLP exporter.
        assertTrue(TelemetryProvider.isMetricsExportDisabled("none"));
        assertTrue(TelemetryProvider.isMetricsExportDisabled(" None "));
        assertFalse(TelemetryProvider.isMetricsExportDisabled(null));
        assertFalse(TelemetryProvider.isMetricsExportDisabled(""));
        assertFalse(TelemetryProvider.isMetricsExportDisabled("otlp"));

        // OTEL_METRIC_EXPORT_INTERVAL is milliseconds; values that cannot be used return null
        // so the caller can warn and fall back to the default.
        assertEquals(Long.valueOf(30000L), TelemetryProvider.parseMetricExportIntervalMs("30000"));
        assertEquals(Long.valueOf(15000L), TelemetryProvider.parseMetricExportIntervalMs(" 15000 "));
        assertNull(TelemetryProvider.parseMetricExportIntervalMs(null));
        assertNull(TelemetryProvider.parseMetricExportIntervalMs(""));
        assertNull(TelemetryProvider.parseMetricExportIntervalMs("30s"));
        assertNull(TelemetryProvider.parseMetricExportIntervalMs("0"));
        assertNull(TelemetryProvider.parseMetricExportIntervalMs("-5"));
    }

    private static Long singlePointValue(MetricData metric, AttributeKey<String> poolNameKey) {
        assertNotNull(metric);
        assertEquals(1, metric.getLongSumData().getPoints().size());
        LongPointData point = metric.getLongSumData().getPoints().iterator().next();
        assertEquals("pool-a", point.getAttributes().get(poolNameKey));
        return point.getValue();
    }
}
