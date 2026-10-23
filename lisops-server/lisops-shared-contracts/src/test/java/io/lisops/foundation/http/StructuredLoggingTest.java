package io.lisops.foundation.http;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.LoggingEvent;
import ch.qos.logback.core.OutputStreamAppender;
import ch.qos.logback.core.status.Status;
import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.lisops.foundation.config.RuntimeProperties;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.slf4j.event.KeyValuePair;
import org.springframework.boot.logging.logback.StructuredLogEncoder;
import org.springframework.core.env.Environment;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.servlet.HandlerMapping;

class StructuredLoggingTest {
    private static final RuntimeProperties RUNTIME = new RuntimeProperties("control-plane", "logging-fixture", "test",
            new RuntimeProperties.Http("http.invalid", 443), null, null);
    private static final ObjectMapper JSON = new ObjectMapper(new JsonFactory()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION));

    @Test void startupLogUsesFrameworkLevelAndRetainsUtcBusinessTimestamp() throws Exception {
        MDC.clear();
        try (var captured = new LogstashCapture(RuntimeIdentityLog.class)) {
            new RuntimeIdentityLog(RUNTIME).started();
            JsonNode record = captured.singleRecord();
            assertCommonFields(record, "service.started");
            assertThat(record.path("instanceId").asText()).isEqualTo("logging-fixture");
            assertThat(record.path("outcome").asText()).isEqualTo("started");
            for (String correlation : List.of("requestId", "traceId", "spanId")) {
                assertThat(record.has(correlation)).isTrue();
                assertThat(record.get(correlation).isNull()).isTrue();
            }
        }
    }

    @Test void requestLogEncodesMdcCorrelationExactlyOnce() throws Exception {
        var metrics = new SimpleMeterRegistry();
        try (var captured = new LogstashCapture(TraceFilter.class)) {
            var request = request();
            var response = new MockHttpServletResponse();
            new TraceFilter(RUNTIME, metrics).doFilter(request, response, (incoming, outgoing) -> {});
            JsonNode record = captured.singleRecord();
            assertCommonFields(record, "http_request");
            assertThat(record.path("requestId").asText()).isEqualTo("logging-request");
            assertThat(record.path("traceId").asText()).isEqualTo("1".repeat(32));
            assertThat(record.path("spanId").asText()).matches("[0-9a-f]{16}").isNotEqualTo("2".repeat(16));
            assertThat(record.path("outcome").asText()).isEqualTo("success");
            assertThat(MDC.getCopyOfContextMap()).isNullOrEmpty();
            assertThat(RequestContext.current()).isNull();
        } finally { metrics.close(); }
    }

    @Test void failedRequestStillProducesLogstashRecordAndClearsContext() throws Exception {
        var metrics = new SimpleMeterRegistry();
        try (var captured = new LogstashCapture(TraceFilter.class)) {
            var response = new MockHttpServletResponse();
            response.setStatus(500);
            var filter = new TraceFilter(RUNTIME, metrics);
            assertThatThrownBy(() -> filter.doFilter(request(), response, (incoming, outgoing) -> {
                throw new IOException("synthetic-failure");
            })).isInstanceOf(IOException.class);
            JsonNode record = captured.singleRecord();
            assertCommonFields(record, "http_request");
            assertThat(record.path("outcome").asText()).isEqualTo("error");
            assertThat(record.toString()).doesNotContain("synthetic-failure");
            assertThat(MDC.getCopyOfContextMap()).isNullOrEmpty();
            assertThat(RequestContext.current()).isNull();
        } finally { metrics.close(); }
    }

    @Test void actualLogstashEncoderRejectsReservedLevelCollision() {
        try (var captured = new LogstashCapture(RuntimeIdentityLog.class)) {
            var event = new LoggingEvent(getClass().getName(), captured.logger, Level.INFO, "collision-fixture", null, null);
            event.setMDCPropertyMap(Map.of());
            event.addKeyValuePair(new KeyValuePair("level", "INFO"));
            assertThatThrownBy(() -> captured.encoder.encode(event)).isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("level");
        }
    }

    private static MockHttpServletRequest request() {
        var request = new MockHttpServletRequest("GET", "/api/v1/identity");
        request.setServletPath("/api/v1/identity");
        request.addHeader("traceparent", "00-" + "1".repeat(32) + "-" + "2".repeat(16) + "-01");
        request.addHeader("X-Request-Id", "logging-request");
        request.setAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE, "/api/v1/identity");
        return request;
    }

    private static void assertCommonFields(JsonNode record, String event) {
        assertThat(record.path("level").asText()).isEqualTo("INFO");
        assertThat(record.path("@timestamp").asText()).isNotEmpty();
        assertThat(record.path("timestamp").asText()).endsWith("Z");
        assertThat(Instant.parse(record.path("timestamp").asText())).isBeforeOrEqualTo(Instant.now());
        assertThat(record.path("service").asText()).isEqualTo("control-plane");
        assertThat(record.path("serviceVersion").asText()).isEqualTo("0.1.0-SNAPSHOT");
        assertThat(record.path("environment").asText()).isEqualTo("test");
        assertThat(record.path("event").asText()).isEqualTo(event);
        assertThat(record.path("durationMs").isNumber()).isTrue();
    }

    private static final class LogstashCapture implements AutoCloseable {
        private final Logger logger;
        private final Level originalLevel;
        private final boolean originalAdditive;
        private final LoggerContext context = new LoggerContext();
        private final StructuredLogEncoder encoder = new StructuredLogEncoder();
        private final OutputStreamAppender<ILoggingEvent> appender = new OutputStreamAppender<>();
        private final ByteArrayOutputStream output = new ByteArrayOutputStream();

        private LogstashCapture(Class<?> source) {
            context.putObject(Environment.class.getName(), new MockEnvironment());
            encoder.setContext(context);
            encoder.setFormat("logstash");
            encoder.start();
            appender.setContext(context);
            appender.setEncoder(encoder);
            appender.setOutputStream(output);
            appender.start();
            logger = (Logger) LoggerFactory.getLogger(source);
            originalLevel = logger.getLevel();
            originalAdditive = logger.isAdditive();
            logger.setLevel(Level.INFO);
            logger.setAdditive(false);
            logger.addAppender(appender);
        }

        private JsonNode singleRecord() throws IOException {
            assertThat(context.getStatusManager().getCopyOfStatusList()).noneMatch(status -> status.getLevel() == Status.ERROR);
            List<String> lines = output.toString(StandardCharsets.UTF_8).lines().toList();
            assertThat(lines).hasSize(1);
            return JSON.readTree(lines.getFirst());
        }

        @Override public void close() {
            logger.detachAppender(appender);
            logger.setLevel(originalLevel);
            logger.setAdditive(originalAdditive);
            appender.stop();
            encoder.stop();
            context.stop();
            MDC.clear();
            RequestContext.clear();
        }
    }
}
