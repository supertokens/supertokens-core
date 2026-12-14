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

package io.supertokens.telemetry;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.common.AttributesBuilder;
import io.opentelemetry.api.logs.LogRecordBuilder;
import io.opentelemetry.api.logs.Severity;
import io.opentelemetry.api.metrics.DoubleHistogram;
import io.opentelemetry.api.metrics.LongCounter;
import io.opentelemetry.api.metrics.Meter;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanBuilder;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.api.trace.TracerProvider;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import io.opentelemetry.context.propagation.ContextPropagators;
import io.opentelemetry.exporter.otlp.logs.OtlpGrpcLogRecordExporter;
import io.opentelemetry.exporter.otlp.metrics.OtlpGrpcMetricExporter;
import io.opentelemetry.exporter.otlp.trace.OtlpGrpcSpanExporter;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.logs.SdkLoggerProvider;
import io.opentelemetry.sdk.logs.export.BatchLogRecordProcessor;
import io.opentelemetry.sdk.metrics.SdkMeterProvider;
import io.opentelemetry.sdk.metrics.SdkMeterProviderBuilder;
import io.opentelemetry.sdk.metrics.export.PeriodicMetricReader;
import io.opentelemetry.sdk.resources.Resource;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.export.BatchSpanProcessor;
import io.opentelemetry.semconv.DbAttributes;
import io.opentelemetry.semconv.ErrorAttributes;
import io.supertokens.Main;
import io.supertokens.ResourceDistributor;
import io.supertokens.config.Config;
import io.supertokens.output.Logging;
import io.supertokens.pluginInterface.multitenancy.TenantIdentifier;
import io.supertokens.pluginInterface.multitenancy.exceptions.TenantOrAppNotFoundException;
import io.supertokens.pluginInterface.opentelemetry.ConnectionPoolMetricsRecorder;
import io.supertokens.pluginInterface.opentelemetry.ConnectionPoolMetricsSupplier;
import io.supertokens.pluginInterface.opentelemetry.DbSpan;
import io.supertokens.pluginInterface.opentelemetry.OtelProvider;
import org.jetbrains.annotations.TestOnly;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static io.opentelemetry.semconv.ServiceAttributes.SERVICE_NAME;

public class TelemetryProvider extends ResourceDistributor.SingletonResource implements OtelProvider {

    private static final String TRACER_NAME = "supertokens-db";
    private static final String METER_NAME = "supertokens-db";

    private static final AttributeKey<String> POOL_NAME_KEY =
            AttributeKey.stringKey("db.client.connection.pool.name");
    private static final AttributeKey<String> CONNECTION_STATE_KEY =
            AttributeKey.stringKey("db.client.connection.state");
    private static final AttributeKey<String> TRANSACTION_ISOLATION_KEY =
            AttributeKey.stringKey("db.transaction.isolation");
    private static final AttributeKey<String> TRANSACTION_OUTCOME_KEY =
            AttributeKey.stringKey("db.transaction.outcome");
    private static final AttributeKey<Boolean> TRANSACTION_RETRIED_KEY =
            AttributeKey.booleanKey("db.transaction.retried");
    private static final AttributeKey<String> TRANSACTION_RETRY_REASON_KEY =
            AttributeKey.stringKey("db.transaction.retry.reason");

    // Explicit bucket boundaries (in seconds) for our sub-10s DB latency histograms, so
    // p50/p90/p99 buckets are meaningful instead of the SDK's default (which is tuned for
    // network-scale latency and puts most DB operations into 2 or 3 buckets).
    private static final List<Double> DB_DURATION_BUCKETS_SECONDS = List.of(
            0.001, 0.005, 0.01, 0.025, 0.05, 0.1, 0.25, 0.5, 1.0, 2.5, 5.0, 10.0);

    private final OpenTelemetry openTelemetry;

    // True when reusing an externally installed GlobalOpenTelemetry (e.g. --javaagent). In
    // that case the agent already emits JDBC CLIENT spans and HikariCP db.client.connection.*
    // metrics, so query spans are INTERNAL (nesting cleanly under/over the agent's) and
    // registerConnectionPoolMetrics hands out the NOOP recorder instead of double-emitting.
    private final boolean externalAgentActive;

    // Pre-created tracer + instruments. Null iff openTelemetry is null.
    private final DbInstruments instruments;

    public static TelemetryProvider getInstance(Main main) {
        TelemetryProvider instance = null;
        try {
            instance = (TelemetryProvider) main.getResourceDistributor()
                    .getResource(TenantIdentifier.BASE_TENANT, RESOURCE_ID);
        } catch (TenantOrAppNotFoundException ignored) {
        }
        return instance;
    }

    public static void initialize(Main main) {
        main.getResourceDistributor()
                .setResource(TenantIdentifier.BASE_TENANT, RESOURCE_ID, new TelemetryProvider(main));
    }

    @Override
    public void createLogEvent(TenantIdentifier tenantIdentifier, String logMessage,
                               String logLevel) {
        createLogEvent(tenantIdentifier, logMessage, logLevel, Map.of());
    }

    @Override
    public void createLogEvent(TenantIdentifier tenantIdentifier, String logMessage,
                               String logLevel, Map<String, String> additionalAttributes) {
        if (openTelemetry == null) {
            return; // no telemetry provider available
        }

        // Emit through the LOGS pipeline (LoggerProvider), not the tracer. Log lines
        // are records, not sampled traces -- they carry a severity and are gated by
        // log level upstream in Logging.java, so they must not ride the (samplable,
        // per-line) span path. getLogsBridge() resolves to the built-in
        // SdkLoggerProvider (BatchLogRecordProcessor -> OTLP), or under --javaagent to
        // the agent's logger provider; both export OTLP logs to the collector.
        LogRecordBuilder record = openTelemetry.getLogsBridge()
                .get("core-logger")
                .logRecordBuilder()
                // Stamp the record with the active span's trace_id + span_id (if any) so
                // an error log is pivotable to its trace during incident investigation.
                // No active span (startup, background threads) -> no trace context, which
                // is correct.
                .setContext(Context.current())
                .setTimestamp(System.currentTimeMillis(), TimeUnit.MILLISECONDS)
                .setSeverity(toSeverity(logLevel))   // Axiom highlights by severity
                .setSeverityText(logLevel)
                .setBody(logMessage)
                .setAttribute(AttributeKey.stringKey("tenant.connectionUriDomain"),
                        tenantIdentifier.getConnectionUriDomain())
                .setAttribute(AttributeKey.stringKey("tenant.appId"), tenantIdentifier.getAppId())
                .setAttribute(AttributeKey.stringKey("tenant.tenantId"), tenantIdentifier.getTenantId());

        if (additionalAttributes != null) {
            for (Map.Entry<String, String> attribute : additionalAttributes.entrySet()) {
                record.setAttribute(AttributeKey.stringKey(attribute.getKey()), attribute.getValue());
            }
        }

        record.emit();
    }

    private static Severity toSeverity(String logLevel) {
        if (logLevel == null) {
            return Severity.UNDEFINED_SEVERITY_NUMBER;
        }
        switch (logLevel.toLowerCase()) {
            case "debug": return Severity.DEBUG;
            case "info":  return Severity.INFO;
            case "warn":  return Severity.WARN;
            case "error": return Severity.ERROR;
            default:      return Severity.INFO;
        }
    }

    @Override
    public boolean isExternalAgentActive() {
        return externalAgentActive;
    }

    @Override
    public DbSpan startDbSpan(String spanName, String dbSystem, String dbNamespace, String operationName,
            String collectionName, String querySummary, String poolName, boolean isTransaction) {
        if (openTelemetry == null || instruments == null) {
            return DbSpan.NOOP;
        }

        // Without a --javaagent our query spans are the only DB spans in the trace, so they
        // must be CLIENT to show up as a database dependency in service maps. With an agent
        // active, the agent itself emits the JDBC CLIENT span; our logical span nests as
        // INTERNAL so the two do not fight over the dependency edge.
        SpanKind kind = isTransaction || externalAgentActive ? SpanKind.INTERNAL : SpanKind.CLIENT;

        SpanBuilder builder = instruments.tracer().spanBuilder(spanName).setSpanKind(kind);
        if (dbSystem != null) {
            builder.setAttribute(DbAttributes.DB_SYSTEM_NAME, dbSystem);
        }
        if (dbNamespace != null) {
            builder.setAttribute(DbAttributes.DB_NAMESPACE, dbNamespace);
        }
        if (operationName != null) {
            builder.setAttribute(DbAttributes.DB_OPERATION_NAME, operationName);
        }
        if (collectionName != null) {
            builder.setAttribute(DbAttributes.DB_COLLECTION_NAME, collectionName);
        }
        if (querySummary != null) {
            builder.setAttribute(DbAttributes.DB_QUERY_SUMMARY, querySummary);
        }
        if (poolName != null) {
            builder.setAttribute(POOL_NAME_KEY, poolName);
        }

        Span span = builder.startSpan();
        Scope scope = span.makeCurrent();
        return new DbSpanImpl(span, scope);
    }

    @Override
    public void recordDbOperationDuration(String dbSystem, String dbNamespace, String operationName,
            String collectionName, String querySummary, String poolName, String errorSqlState,
            double durationSeconds) {
        if (instruments == null) {
            return;
        }
        AttributesBuilder attributes = Attributes.builder();
        if (dbSystem != null) {
            attributes.put(DbAttributes.DB_SYSTEM_NAME, dbSystem);
        }
        if (dbNamespace != null) {
            attributes.put(DbAttributes.DB_NAMESPACE, dbNamespace);
        }
        if (operationName != null) {
            attributes.put(DbAttributes.DB_OPERATION_NAME, operationName);
        }
        if (collectionName != null) {
            attributes.put(DbAttributes.DB_COLLECTION_NAME, collectionName);
        }
        if (querySummary != null) {
            attributes.put(DbAttributes.DB_QUERY_SUMMARY, querySummary);
        }
        if (poolName != null) {
            attributes.put(POOL_NAME_KEY, poolName);
        }
        if (errorSqlState != null && !errorSqlState.isEmpty()) {
            attributes.put(DbAttributes.DB_RESPONSE_STATUS_CODE, errorSqlState);
            attributes.put(ErrorAttributes.ERROR_TYPE, errorSqlState);
        }
        instruments.dbOperationDuration().record(durationSeconds, attributes.build());
    }

    @Override
    public void recordDbTransaction(String dbSystem, String poolName, String isolationLevel, String outcome,
            int attempts, double durationSeconds) {
        if (instruments == null) {
            return;
        }
        AttributesBuilder attributes = Attributes.builder();
        if (dbSystem != null) {
            attributes.put(DbAttributes.DB_SYSTEM_NAME, dbSystem);
        }
        if (poolName != null) {
            attributes.put(POOL_NAME_KEY, poolName);
        }
        if (isolationLevel != null) {
            attributes.put(TRANSACTION_ISOLATION_KEY, isolationLevel);
        }
        if (outcome != null) {
            attributes.put(TRANSACTION_OUTCOME_KEY, outcome);
        }
        attributes.put(TRANSACTION_RETRIED_KEY, attempts > 1);
        instruments.dbTransactionDuration().record(durationSeconds, attributes.build());
    }

    @Override
    public void recordDbTransactionRetry(String dbSystem, String poolName, String reason) {
        if (instruments == null) {
            return;
        }
        AttributesBuilder attributes = Attributes.builder();
        if (dbSystem != null) {
            attributes.put(DbAttributes.DB_SYSTEM_NAME, dbSystem);
        }
        if (poolName != null) {
            attributes.put(POOL_NAME_KEY, poolName);
        }
        if (reason != null) {
            attributes.put(TRANSACTION_RETRY_REASON_KEY, reason);
        }
        instruments.dbTransactionRetries().add(1, attributes.build());
    }

    @Override
    public ConnectionPoolMetricsRecorder registerConnectionPoolMetrics(String poolName,
            ConnectionPoolMetricsSupplier supplier) {
        // When an external --javaagent is active, its hikaricp instrumentation already emits
        // db.client.connection.* metrics for the same pools - registering ours would
        // double-count every gauge. Same when telemetry is disabled entirely.
        if (externalAgentActive || instruments == null || supplier == null) {
            return ConnectionPoolMetricsRecorder.NOOP;
        }
        final String poolTag = poolName == null ? "unknown" : poolName;
        final Attributes poolAttributes = Attributes.of(POOL_NAME_KEY, poolTag);
        final Attributes usedPoolAttributes = Attributes.of(CONNECTION_STATE_KEY, "used", POOL_NAME_KEY, poolTag);
        final Attributes idlePoolAttributes = Attributes.of(CONNECTION_STATE_KEY, "idle", POOL_NAME_KEY, poolTag);
        Meter meter = openTelemetry.getMeter(METER_NAME);

        // The observable (gauge) registrations below must be unregistered when the pool goes
        // away (tenant storage closed), otherwise we keep polling a dead supplier forever.
        List<AutoCloseable> gaugeRegistrations = new ArrayList<>(4);
        gaugeRegistrations.add(meter.upDownCounterBuilder("db.client.connection.count")
                .setDescription("The number of connections that are currently in the state described by "
                        + "db.client.connection.state.")
                .setUnit("{connection}")
                .buildWithCallback(measurement -> {
                    measurement.record(supplier.getActiveConnections(), usedPoolAttributes);
                    measurement.record(supplier.getIdleConnections(), idlePoolAttributes);
                }));
        gaugeRegistrations.add(meter.upDownCounterBuilder("db.client.connection.pending_requests")
                .setDescription("The number of current pending requests for an open connection.")
                .setUnit("{request}")
                .buildWithCallback(measurement -> measurement.record(supplier.getPendingThreads(), poolAttributes)));
        gaugeRegistrations.add(meter.upDownCounterBuilder("db.client.connection.max")
                .setDescription("The maximum number of open connections allowed.")
                .setUnit("{connection}")
                .buildWithCallback(measurement -> measurement.record(supplier.getMaxConnections(), poolAttributes)));
        gaugeRegistrations.add(meter.upDownCounterBuilder("db.client.connection.idle.min")
                .setDescription("The minimum number of idle open connections allowed.")
                .setUnit("{connection}")
                .buildWithCallback(measurement -> measurement.record(supplier.getMinConnections(), poolAttributes)));

        return new ConnectionPoolMetricsRecorder() {
            private volatile boolean closed = false;

            @Override
            public void recordConnectionCreatedMillis(long millis) {
                if (closed) {
                    return;
                }
                instruments.poolCreateTime().record(millis / 1000.0, poolAttributes);
            }

            @Override
            public void recordConnectionAcquiredNanos(long nanos) {
                if (closed) {
                    return;
                }
                instruments.poolWaitTime().record(nanos / 1_000_000_000.0, poolAttributes);
            }

            @Override
            public void recordConnectionUsageMillis(long millis) {
                if (closed) {
                    return;
                }
                instruments.poolUseTime().record(millis / 1000.0, poolAttributes);
            }

            @Override
            public void recordConnectionTimeout() {
                if (closed) {
                    return;
                }
                instruments.poolTimeouts().add(1, poolAttributes);
            }

            @Override
            public void close() {
                if (closed) {
                    return;
                }
                closed = true;
                for (AutoCloseable registration : gaugeRegistrations) {
                    try {
                        registration.close();
                    } catch (Exception ignored) {
                        // a failed unregister must not break pool shutdown
                    }
                }
            }
        };
    }

    /**
     * Holds the tracer and all OTel instruments this provider pre-creates, so the hot paths
     * never re-resolve them from the provider. All components are non-null whenever
     * {@link #create} returned a value.
     */
    private record DbInstruments(Tracer tracer, DoubleHistogram dbOperationDuration,
            DoubleHistogram dbTransactionDuration, LongCounter dbTransactionRetries,
            DoubleHistogram poolWaitTime, DoubleHistogram poolUseTime, DoubleHistogram poolCreateTime,
            LongCounter poolTimeouts) {

        static DbInstruments create(OpenTelemetry openTelemetry) {
            if (openTelemetry == null) {
                return null;
            }
            Tracer tracer = openTelemetry.getTracer(TRACER_NAME);
            Meter meter = openTelemetry.getMeter(METER_NAME);
            return new DbInstruments(
                    tracer,
                    meter.histogramBuilder("db.client.operation.duration")
                            .setDescription("Duration of database client operations.")
                            .setUnit("s")
                            .setExplicitBucketBoundariesAdvice(DB_DURATION_BUCKETS_SECONDS)
                            .build(),
                    meter.histogramBuilder("supertokens.db.transaction.duration")
                            .setDescription("Total duration of SuperTokens database transactions including retries.")
                            .setUnit("s")
                            .setExplicitBucketBoundariesAdvice(DB_DURATION_BUCKETS_SECONDS)
                            .build(),
                    meter.counterBuilder("supertokens.db.transaction.retries")
                            .setDescription("Number of SuperTokens database transaction retries due to "
                                    + "serialization, deadlock, or lock contention.")
                            .setUnit("{retry}")
                            .build(),
                    meter.histogramBuilder("db.client.connection.wait_time")
                            .setDescription("Time spent waiting to acquire a connection from the pool.")
                            .setUnit("s")
                            .setExplicitBucketBoundariesAdvice(DB_DURATION_BUCKETS_SECONDS)
                            .build(),
                    meter.histogramBuilder("db.client.connection.use_time")
                            .setDescription("Time a connection is used before being returned to the pool.")
                            .setUnit("s")
                            .setExplicitBucketBoundariesAdvice(DB_DURATION_BUCKETS_SECONDS)
                            .build(),
                    meter.histogramBuilder("db.client.connection.create_time")
                            .setDescription("Time spent establishing a new database connection.")
                            .setUnit("s")
                            .setExplicitBucketBoundariesAdvice(DB_DURATION_BUCKETS_SECONDS)
                            .build(),
                    meter.counterBuilder("db.client.connection.timeouts")
                            .setDescription("Number of database connection acquisition timeouts.")
                            .setUnit("{timeout}")
                            .build());
        }
    }

    /** A {@link DbSpan} backed by a real OTel span. */
    private static final class DbSpanImpl implements DbSpan {
        private final Span span;
        private final Scope scope;
        private boolean ended = false;

        DbSpanImpl(Span span, Scope scope) {
            this.span = span;
            this.scope = scope;
        }

        @Override
        public void setAttribute(String key, String value) {
            if (key != null && value != null) {
                span.setAttribute(key, value);
            }
        }

        @Override
        public void setAttribute(String key, long value) {
            if (key != null) {
                span.setAttribute(key, value);
            }
        }

        @Override
        public void recordError(String sqlState, Throwable error) {
            // Driver messages can contain bound values (pgjdbc includes the server Detail, e.g. the
            // duplicate key), so like MethodSpanner only the exception type is recorded.
            String exceptionType = error == null ? null : error.getClass().getName();
            if (exceptionType != null) {
                span.addEvent("exception",
                        Attributes.of(AttributeKey.stringKey("exception.type"), exceptionType));
            }
            span.setStatus(StatusCode.ERROR, exceptionType);
            if (sqlState != null) {
                span.setAttribute(DbAttributes.DB_RESPONSE_STATUS_CODE, sqlState);
            }
            // error.type: the SQL state when we have one, else the exception's class name
            span.setAttribute(ErrorAttributes.ERROR_TYPE,
                    sqlState != null ? sqlState : error != null ? error.getClass().getName() : "unknown");
        }

        @Override
        public void close() {
            if (ended) {
                return;
            }
            ended = true;
            scope.close(); // restore the caller's context first
            span.end();
        }
    }

    private static OpenTelemetry initializeOpenTelemetry(Main main) {
        String collectorUri = Config.getBaseConfig(main).getOtelCollectorConnectionURI();

        if (collectorUri == null || collectorUri.isEmpty()) {
            Logging.info(main, TenantIdentifier.BASE_TENANT,
                    "OpenTelemetry telemetry disabled: no otel_collector_connection_uri configured.", true);
            return null;
        }

        // If a TelemetryProvider was already initialized for another Main instance (tests
        // spin up several), reuse its SDK instead of building (and exporting from) a second.
        TelemetryProvider existing = getInstance(main);
        if (existing != null && existing.openTelemetry != null) {
            return existing.openTelemetry; // already initialized
        }

        String serviceName = resolveServiceName();
        Logging.info(main, TenantIdentifier.BASE_TENANT,
                "OpenTelemetry telemetry enabled: exporting traces, logs and metrics to " + collectorUri
                        + " as service.name=" + serviceName, true);

        Resource resource = Resource.getDefault().toBuilder()
                .put(SERVICE_NAME, serviceName)
                .build();

        SdkTracerProvider sdkTracerProvider =
                SdkTracerProvider.builder()
                        .setResource(resource)
                        .addSpanProcessor(BatchSpanProcessor.builder(OtlpGrpcSpanExporter.builder()
                                .setEndpoint(collectorUri) // otel collector
                                .build()).build())
                        .build();

        // Without a metric reader the meter provider records nothing and exports nothing, so
        // OTEL_METRICS_EXPORTER=none switches metrics off the same way it does for the OTel
        // autoconfigured SDK (which this hand-built one does not go through).
        SdkMeterProviderBuilder meterProviderBuilder = SdkMeterProvider.builder().setResource(resource);
        if (isMetricsExportDisabled(System.getenv("OTEL_METRICS_EXPORTER"))) {
            Logging.info(main, TenantIdentifier.BASE_TENANT,
                    "OpenTelemetry metrics export disabled: OTEL_METRICS_EXPORTER=none.", true);
        } else {
            meterProviderBuilder.registerMetricReader(
                    PeriodicMetricReader.builder(
                                    OtlpGrpcMetricExporter.builder()
                                            .setEndpoint(collectorUri)
                                            .build())
                            .setInterval(resolveMetricExportIntervalMs(main), TimeUnit.MILLISECONDS)
                            .build());
        }
        SdkMeterProvider sdkMeterProvider = meterProviderBuilder.build();

        OpenTelemetrySdk sdk =
                OpenTelemetrySdk.builder()
                        .setTracerProvider(sdkTracerProvider)
                        .setMeterProvider(sdkMeterProvider)
                        .setPropagators(ContextPropagators.create(W3CTraceContextPropagator.getInstance()))
                        .setLoggerProvider(
                                SdkLoggerProvider.builder()
                                        .setResource(resource)
                                        .addLogRecordProcessor(
                                                BatchLogRecordProcessor.builder(
                                                                OtlpGrpcLogRecordExporter.builder()
                                                                        .setEndpoint(collectorUri)
                                                                        .build())

                                                        .build())
                                        .build())
                        .build();

        // Install the SDK globally so GlobalOpenTelemetry.get() resolves to it even without
        // --javaagent (MethodSpanner and the javaagent-less instrumentation read the global).
        // set() throws IllegalStateException when something else got there first (e.g. a noop
        // installed by an earlier GlobalOpenTelemetry.get()); the core's own DB spans, metrics
        // and logs still work because they use the instance field, but method spans do not.
        try {
            GlobalOpenTelemetry.set(sdk);
        } catch (IllegalStateException e) {
            Logging.warn(main, TenantIdentifier.BASE_TENANT,
                    "OpenTelemetry: could not register the built-in SDK globally, method spans will not be "
                            + "exported: " + e.getMessage());
        }

        // Add hook to close SDK, which flushes logs, spans and metrics
        Runtime.getRuntime().addShutdownHook(new Thread(sdk::close));
        return sdk;
    }

    /**
     * @return whether {@code OTEL_METRICS_EXPORTER} (passed in as {@code otelMetricsExporter})
     * asks for no metric exporter. The built-in SDK only exports metrics over OTLP, so any other
     * value keeps that exporter.
     */
    public static boolean isMetricsExportDisabled(String otelMetricsExporter) {
        return otelMetricsExporter != null && otelMetricsExporter.trim().equalsIgnoreCase("none");
    }

    /**
     * @return the metric export interval in milliseconds, from the {@code OTEL_METRIC_EXPORT_INTERVAL}
     * env var when it parses to a positive long, else the OTel default of one minute. An interval
     * that is set but cannot be used is logged as a warning.
     */
    private static long resolveMetricExportIntervalMs(Main main) {
        String interval = System.getenv("OTEL_METRIC_EXPORT_INTERVAL");
        Long parsed = parseMetricExportIntervalMs(interval);
        if (parsed != null) {
            return parsed;
        }
        if (interval != null && !interval.trim().isEmpty()) {
            Logging.warn(main, TenantIdentifier.BASE_TENANT,
                    "OpenTelemetry: ignoring OTEL_METRIC_EXPORT_INTERVAL=" + interval
                            + ", it must be a positive number of milliseconds; using 60000.");
        }
        return 60_000L;
    }

    /**
     * @return {@code interval} as a positive number of milliseconds, or null when it is unset,
     * not a number (e.g. {@code 30s}) or not positive.
     */
    public static Long parseMetricExportIntervalMs(String interval) {
        if (interval == null || interval.trim().isEmpty()) {
            return null;
        }
        try {
            long parsed = Long.parseLong(interval.trim());
            return parsed > 0 ? parsed : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * Resolves the OTel service.name. Precedence:
     *   1. OTEL_SERVICE_NAME env var (explicit override),
     *   2. the ECS service name from the task metadata endpoint (v4) -- present when
     *      the task belongs to a service (ECS agent >= 1.63.1),
     *   3. "supertokens-core" (local/dev, or a task not managed by a service).
     * The collector's resourcedetection ecs detector does NOT expose the service
     * name, so we read it here and put it on the Resource shared by traces and logs.
     */
    private static String resolveServiceName() {
        String explicit = System.getenv("OTEL_SERVICE_NAME");
        if (explicit != null && !explicit.isEmpty()) {
            return explicit;
        }

        String metadataUri = System.getenv("ECS_CONTAINER_METADATA_URI_V4");
        if (metadataUri != null && !metadataUri.isEmpty()) {
            try {
                HttpURLConnection conn =
                        (HttpURLConnection) URI.create(metadataUri + "/task").toURL().openConnection();
                conn.setConnectTimeout(2000);
                conn.setReadTimeout(2000);
                try (InputStream in = conn.getInputStream()) {
                    String body = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                    JsonObject task = JsonParser.parseString(body).getAsJsonObject();
                    if (task.has("ServiceName") && !task.get("ServiceName").isJsonNull()) {
                        String svc = task.get("ServiceName").getAsString();
                        if (svc != null && !svc.isEmpty()) {
                            return svc;
                        }
                    }
                } finally {
                    conn.disconnect();
                }
            } catch (Exception ignored) {
                // ECS metadata unavailable, unreachable, or task not in a service -- use the default.
            }
        }

        return "supertokens-core";
    }

    @TestOnly
    public static void resetForTest() {
        GlobalOpenTelemetry.resetForTest();
    }

    public static void closeTelemetry(Main main) {
        TelemetryProvider provider = getInstance(main);
        if (provider == null) {
            return;
        }
        OpenTelemetry telemetry = provider.openTelemetry;
        if (telemetry instanceof OpenTelemetrySdk sdk) {
            sdk.close();
        }
        if (Main.isTesting && !provider.externalAgentActive && telemetry instanceof OpenTelemetrySdk) {
            // Give the next test's Main a clean global, otherwise it would see this Main's
            // (now closed) SDK installed globally and mistake it for an external agent.
            GlobalOpenTelemetry.resetForTest();
        }
    }

    private TelemetryProvider(Main main) {
        // If a real OpenTelemetry SDK is already installed globally (e.g. by the
        // --javaagent), reuse it instead of building a duplicate. We must detect
        // this via the tracer provider, NOT via equals(noop()): GlobalOpenTelemetry
        // wraps whatever is set in a private ObfuscatedOpenTelemetry that does not
        // override equals(), so get().equals(OpenTelemetry.noop()) is NEVER true --
        // even when nothing real was installed and the wrapper merely delegates to
        // noop. The wrapper does delegate getTracerProvider(), so comparing against
        // the noop tracer provider correctly distinguishes "agent installed" from
        // "no agent". Without this, the agent-less path silently returns the noop
        // SDK and exports nothing. getOrNoop() (unlike get()) does not install the noop
        // globally when nothing is set, which would make the later GlobalOpenTelemetry.set(sdk)
        // in initializeOpenTelemetry fail.
        OpenTelemetry global = GlobalOpenTelemetry.getOrNoop();
        OpenTelemetry otel;
        boolean external;
        if (global != null && global.getTracerProvider() != TracerProvider.noop()) {
            Logging.info(main, TenantIdentifier.BASE_TENANT,
                    "OpenTelemetry: reusing externally-installed global SDK (e.g. --javaagent); "
                            + "the core's built-in exporter is not used.", true);
            external = true;
            otel = global;
        } else {
            external = false;
            otel = initializeOpenTelemetry(main);
        }
        this.openTelemetry = otel;
        this.externalAgentActive = external;
        this.instruments = DbInstruments.create(otel);
    }

    /**
     * Test-only: builds a provider over a caller-supplied OpenTelemetry (typically an
     * in-memory SDK wired to in-process exporters), without touching the collector, the
     * environment or the global instance.
     */
    @TestOnly
    public TelemetryProvider(OpenTelemetry openTelemetry, boolean externalAgentActive) {
        this.openTelemetry = openTelemetry;
        this.externalAgentActive = externalAgentActive;
        this.instruments = DbInstruments.create(openTelemetry);
    }
}
