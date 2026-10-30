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
import io.lisops.foundation.observability.TracePropagation;
import io.lisops.foundation.observability.TracingTestSupport;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.AfterEach;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.slf4j.event.KeyValuePair;
import org.springframework.boot.logging.logback.StructuredLogEncoder;
import org.springframework.core.env.Environment;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.servlet.HandlerMapping;

/** 通过真实 Logstash 编码器验证事件字段、MDC 唯一性和异常后的上下文清理。 */
class StructuredLoggingTest {
    private final OpenTelemetrySdk telemetry = TracingTestSupport.sdk();
    private static final RuntimeProperties RUNTIME = new RuntimeProperties("control-plane", "logging-fixture", "test",
            new RuntimeProperties.Http("http.invalid", 443), null, null);
    private static final ObjectMapper JSON = new ObjectMapper(new JsonFactory()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION));

    /** 每个测试独占 SDK，关闭后不遗留全局提供者。 */
    @AfterEach void closeTelemetry() { telemetry.close(); }

    /**
     * 验证启动事件使用框架级别、UTC 业务时间及明确为空的关联字段。
     *
     * @throws Exception 真实日志编码捕获或严格 JSON 读取失败
     */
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

    /**
     * 验证请求关联字段只编码一次且请求后清理 MDC 和业务上下文。
     *
     * @throws Exception 真实日志编码捕获或严格 JSON 读取失败
     */
    @Test void requestLogEncodesMdcCorrelationExactlyOnce() throws Exception {
        var metrics = new SimpleMeterRegistry();
        try (var captured = new LogstashCapture(TraceFilter.class)) {
            var request = request();
            var response = new MockHttpServletResponse();
            new TraceFilter(RUNTIME, metrics, new TracePropagation(telemetry)).doFilter(request, response, (incoming, outgoing) -> {});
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

    /**
     * 验证抛异常时仍记录安全失败事件，并清空所有线程关联状态。
     *
     * @throws Exception 真实日志编码捕获或严格 JSON 读取失败
     */
    @Test void failedRequestStillProducesLogstashRecordAndClearsContext() throws Exception {
        var metrics = new SimpleMeterRegistry();
        try (var captured = new LogstashCapture(TraceFilter.class)) {
            var response = new MockHttpServletResponse();
            response.setStatus(500);
            var filter = new TraceFilter(RUNTIME, metrics, new TracePropagation(telemetry));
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

    /** 验证自定义键不能覆盖编码器保留的日志级别字段。 */
    @Test void actualLogstashEncoderRejectsReservedLevelCollision() {
        try (var captured = new LogstashCapture(RuntimeIdentityLog.class)) {
            var event = new LoggingEvent(getClass().getName(), captured.logger, Level.INFO, "collision-fixture", null, null);
            event.setMDCPropertyMap(Map.of());
            event.addKeyValuePair(new KeyValuePair("level", "INFO"));
            assertThatThrownBy(() -> captured.encoder.encode(event)).isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("level");
        }
    }

    /**
     * 创建带固定追踪标识和框架路由模板的日志请求夹具。
     *
     * @return 具有固定 W3C 链路、请求标识及路由模板的模拟请求
     */
    private static MockHttpServletRequest request() {
        var request = new MockHttpServletRequest("GET", "/api/v1/identity");
        request.setServletPath("/api/v1/identity");
        request.addHeader("traceparent", "00-" + "1".repeat(32) + "-" + "2".repeat(16) + "-01");
        request.addHeader("X-Request-Id", "logging-request");
        request.setAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE, "/api/v1/identity");
        return request;
    }

    /**
     * 核对所有日志事件共享的框架级别、UTC 时间、身份及耗时字段。
     *
     * @param record 通过严格 JSON 解码的结构化日志事件
     * @param event 本例预期的固定日志事件名称
     */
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

    /** 临时捕获指定类的真实结构化日志，并在结束时恢复原日志环境。 */
    private static final class LogstashCapture implements AutoCloseable {
        private final Logger logger;
        private final Level originalLevel;
        private final boolean originalAdditive;
        private final LoggerContext context = new LoggerContext();
        private final StructuredLogEncoder encoder = new StructuredLogEncoder();
        private final OutputStreamAppender<ILoggingEvent> appender = new OutputStreamAppender<>();
        private final ByteArrayOutputStream output = new ByteArrayOutputStream();

        /**
         * 创建独立 Logstash 编码器和输出流，临时接管指定日志器并保存原设置。
         *
         * @param source 需要临时捕获结构化日志的来源类型
         */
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

        /**
         * 断言编码器无内部错误且只输出一条记录，再按重复键严格规则解码。
         *
         * @return 严格重复键规则解析出的唯一日志事件 JSON
         * @throws IOException 网络、请求正文或受控资源读取失败
         */
        private JsonNode singleRecord() throws IOException {
            assertThat(context.getStatusManager().getCopyOfStatusList()).noneMatch(status -> status.getLevel() == Status.ERROR);
            List<String> lines = output.toString(StandardCharsets.UTF_8).lines().toList();
            assertThat(lines).hasSize(1);
            return JSON.readTree(lines.getFirst());
        }

        /** 恢复原日志器设置并停止编码资源，同时清理 MDC 与请求上下文。 */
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
