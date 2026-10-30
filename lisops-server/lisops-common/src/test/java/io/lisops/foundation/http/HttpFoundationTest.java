package io.lisops.foundation.http;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import io.lisops.foundation.config.RuntimeProperties;
import io.lisops.foundation.observability.TracePropagation;
import io.lisops.foundation.observability.TracingTestSupport;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import java.net.URI;
import java.time.Duration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/** 验证统一 HTTP 错误信封、Bean 约束、W3C 链路传播与低基数指标。 */
class HttpFoundationTest {
    private MockMvc mvc;
    private SimpleMeterRegistry registry;
    private OpenTelemetrySdk telemetry;

    /** 组装独立 MVC、异常处理和追踪过滤器，隔离真实外部依赖。 */
    @BeforeEach void configure() {
        registry = new SimpleMeterRegistry();
        telemetry = TracingTestSupport.sdk();
        RuntimeProperties properties = new RuntimeProperties("control-plane", "test-instance", "test",
                new RuntimeProperties.Http("http.invalid", 443), null,
                new RuntimeProperties.Ai(URI.create("https://ai.invalid:443"), Duration.ofMillis(500)));
        mvc = MockMvcBuilders.standaloneSetup(new IdentityController(properties), new FoundationTestController())
                .setControllerAdvice(new ApiExceptionHandler()).addFilters(new TraceFilter(properties, registry, new TracePropagation(telemetry)))
                .addDispatcherServletCustomizer(servlet -> servlet.setThrowExceptionIfNoHandlerFound(true)).build();
    }

    /** 关闭每个边界测试独占的 SDK 与指标资源。 */
    @AfterEach void closeTelemetry() { telemetry.close(); registry.close(); }

    /**
     * 验证缺少必填和超长字段返回不同稳定错误码，合法载荷可回显。
     *
     * @throws Exception 模拟 MVC 请求执行失败
     */
    @Test void validationDistinguishesRequiredAndLength() throws Exception {
        mvc.perform(post("/foundation/http/validate").contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("VALIDATION_REQUIRED"));
        mvc.perform(post("/foundation/http/validate").contentType(MediaType.APPLICATION_JSON)
                .content("{\"label\":\"" + "x".repeat(33) + "\"}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("VALIDATION_SIZE"));
        mvc.perform(post("/foundation/http/validate").contentType(MediaType.APPLICATION_JSON).content("{\"label\":\"valid\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.label").value("valid"));
    }

    /**
     * 验证缺失接口、冲突及未知异常遵循契约，并隐藏合成敏感原文。
     *
     * @throws Exception 模拟 MVC 请求执行失败
     */
    @Test void errorsUseStableContractWithoutOriginalException() throws Exception {
        mvc.perform(get("/unimplemented-business")).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("NOT_FOUND"));
        mvc.perform(post("/foundation/http/conflict")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CONFLICT"));
        String body = mvc.perform(post("/foundation/http/failure")).andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.code").value("INTERNAL_ERROR")).andReturn().getResponse().getContentAsString();
        assertThat(body).doesNotContain("synthetic_sql", "synthetic_secret", "third_party_token", "IllegalStateException");
    }

    /**
     * 验证合法 W3C 追踪优先且服务端创建新跨度，结束后上下文被清理。
     *
     * @throws Exception 模拟 MVC 请求执行失败
     */
    @Test void w3cTraceWinsAndServerSpanIsNew() throws Exception {
        String incoming = "00-11111111111111111111111111111111-2222222222222222-01";
        var response = mvc.perform(get("/api/v1/identity").header("traceparent", incoming)
                .header("X-Trace-Id", "33333333333333333333333333333333").header("X-Request-Id", "request-a"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.traceId").value("11111111111111111111111111111111"))
                .andExpect(jsonPath("$.requestId").value("request-a")).andReturn().getResponse();
        assertThat(response.getHeader("traceparent")).startsWith("00-11111111111111111111111111111111-").isNotEqualTo(incoming);
        assertThat(RequestContext.current()).isNull();
    }

    /**
     * 验证非法头被替换为安全标识，且指标仅使用已匹配路由模板。
     *
     * @throws Exception 模拟 MVC 请求执行失败
     */
    @Test void invalidHeadersCannotInjectLogsOrMetricLabels() throws Exception {
        var response = mvc.perform(get("/api/v1/identity").header("X-Trace-Id", "bad\r\nlog")
                .header("X-Request-Id", "bad\nrequest")).andExpect(status().isOk()).andReturn().getResponse();
        assertThat(response.getHeader("X-Trace-Id")).matches("[a-f0-9]{32}");
        assertThat(response.getHeader("X-Request-Id")).matches("[a-f0-9]{32}");
        assertThat(registry.find("lisops.http.requests").tag("route", "/api/v1/identity").counter().count()).isEqualTo(1);
    }
}
