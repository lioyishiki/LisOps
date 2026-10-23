package io.lisops.foundation.http;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import io.lisops.foundation.config.RuntimeProperties;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.net.URI;
import java.time.Duration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class HttpFoundationTest {
    private MockMvc mvc;
    private SimpleMeterRegistry registry;

    @BeforeEach void configure() {
        registry = new SimpleMeterRegistry();
        RuntimeProperties properties = new RuntimeProperties("control-plane", "test-instance", "test",
                new RuntimeProperties.Http("http.invalid", 443), null,
                new RuntimeProperties.Ai(URI.create("https://ai.invalid:443"), Duration.ofMillis(500)));
        mvc = MockMvcBuilders.standaloneSetup(new IdentityController(properties), new FoundationTestController())
                .setControllerAdvice(new ApiExceptionHandler()).addFilters(new TraceFilter(properties, registry))
                .addDispatcherServletCustomizer(servlet -> servlet.setThrowExceptionIfNoHandlerFound(true)).build();
    }

    @Test void validationDistinguishesRequiredAndLength() throws Exception {
        mvc.perform(post("/foundation/http/validate").contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("VALIDATION_REQUIRED"));
        mvc.perform(post("/foundation/http/validate").contentType(MediaType.APPLICATION_JSON)
                .content("{\"label\":\"" + "x".repeat(33) + "\"}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("VALIDATION_SIZE"));
        mvc.perform(post("/foundation/http/validate").contentType(MediaType.APPLICATION_JSON).content("{\"label\":\"valid\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.label").value("valid"));
    }

    @Test void errorsUseStableContractWithoutOriginalException() throws Exception {
        mvc.perform(get("/unimplemented-business")).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("NOT_FOUND"));
        mvc.perform(post("/foundation/http/conflict")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CONFLICT"));
        String body = mvc.perform(post("/foundation/http/failure")).andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.code").value("INTERNAL_ERROR")).andReturn().getResponse().getContentAsString();
        assertThat(body).doesNotContain("synthetic_sql", "synthetic_secret", "third_party_token", "IllegalStateException");
    }

    @Test void w3cTraceWinsAndServerSpanIsNew() throws Exception {
        String incoming = "00-11111111111111111111111111111111-2222222222222222-01";
        var response = mvc.perform(get("/api/v1/identity").header("traceparent", incoming)
                .header("X-Trace-Id", "33333333333333333333333333333333").header("X-Request-Id", "request-a"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.traceId").value("11111111111111111111111111111111"))
                .andExpect(jsonPath("$.requestId").value("request-a")).andReturn().getResponse();
        assertThat(response.getHeader("traceparent")).startsWith("00-11111111111111111111111111111111-").isNotEqualTo(incoming);
        assertThat(RequestContext.current()).isNull();
    }

    @Test void invalidHeadersCannotInjectLogsOrMetricLabels() throws Exception {
        var response = mvc.perform(get("/api/v1/identity").header("X-Trace-Id", "bad\r\nlog")
                .header("X-Request-Id", "bad\nrequest")).andExpect(status().isOk()).andReturn().getResponse();
        assertThat(response.getHeader("X-Trace-Id")).matches("[a-f0-9]{32}");
        assertThat(response.getHeader("X-Request-Id")).matches("[a-f0-9]{32}");
        assertThat(registry.find("lisops.http.requests").tag("route", "/api/v1/identity").counter().count()).isEqualTo(1);
    }
}
