package io.lisops.apigateway.runtime;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.lisops.foundation.http.ApiException;
import io.lisops.foundation.observability.TracePropagation;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.StatusCode;
import jakarta.validation.ConstraintViolationException;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.annotation.Order;
import org.springframework.core.io.buffer.DataBufferLimitException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.web.bind.support.WebExchangeBindException;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.ServerWebInputException;
import org.springframework.web.server.WebExceptionHandler;
import reactor.core.publisher.Mono;

/** 在 WebFilter 和官方路由之外统一映射异常，错误正文不回显解析内容或上游秘密。 */
@Order(-2)
public final class GatewayErrorWebExceptionHandler implements WebExceptionHandler {
    private static final Logger LOG = LoggerFactory.getLogger(GatewayErrorWebExceptionHandler.class);
    private static final List<String> UPSTREAM_HEADERS = List.of(HttpHeaders.SET_COOKIE, HttpHeaders.CONTENT_TYPE,
            HttpHeaders.CONTENT_DISPOSITION, HttpHeaders.CONTENT_LENGTH, HttpHeaders.CONTENT_ENCODING,
            HttpHeaders.TRANSFER_ENCODING, HttpHeaders.LOCATION);
    private final ObjectMapper json;
    private final TracePropagation tracing;

    /**
     * 绑定官方 JSON 编码器与当前运行角色唯一的追踪 SDK。
     *
     * @param json 官方 JSON 编码器
     * @param tracing 当前运行角色唯一的真实 SDK 传播边界
     */
    public GatewayErrorWebExceptionHandler(ObjectMapper json, TracePropagation tracing) {
        this.json = json;
        this.tracing = tracing;
    }

    /**
     * 将尚未提交的失败转换为统一信封，保留已提交响应的传输失败语义。
     *
     * @param exchange 当前响应式请求与响应
     * @param failure 待映射且不可回显原文的异常
     * @return 统一错误响应；已经提交的传输错误继续交由服务器终止连接
     */
    @Override public Mono<Void> handle(ServerWebExchange exchange, Throwable failure) {
        if (exchange.getResponse().isCommitted()) return Mono.error(failure);
        ErrorContract contract = contract(failure);
        Span earlySpan = earlyContext(exchange);
        return write(exchange, contract).doFinally(signal -> finishEarlySpan(earlySpan, contract.status()));
    }

    /**
     * 对过滤器之前的框架失败使用同一 SDK 创建并结束真实跨度，不伪造标识或创建备用 SDK。
     *
     * @param exchange 尚未拥有观测边界的框架请求
     * @return 本方法拥有的跨度；正常过滤链已有上下文时为空
     */
    private Span earlyContext(ServerWebExchange exchange) {
        if (ReactiveRequestContext.isBound(exchange)) return null;
        var headers = exchange.getRequest().getHeaders();
        Span span = tracing.serverSpan(GatewayObservabilityFilter.method(exchange), headers.getFirst("traceparent"), headers.getFirst("X-Trace-Id"));
        ReactiveRequestContext.attach(exchange, tracing.requestContext(span,
                GatewayObservabilityFilter.requestId(headers.getFirst("X-Request-Id"))));
        return span;
    }

    /**
     * 结束仅由异常处理器创建的早期跨度，不干预正常过滤链拥有的跨度。
     *
     * @param span 仅本处理器创建的早期跨度
     * @param status 固定公开错误状态
     */
    private static void finishEarlySpan(Span span, int status) {
        if (span == null) return;
        span.setAttribute("http.response.status_code", status);
        if (status >= 500) span.setStatus(StatusCode.ERROR);
        span.end();
    }

    /**
     * 清除失败上游留下的实体及 Cookie 头，再通过官方响应缓冲写入安全信封。
     *
     * @param exchange 当前尚未提交的响应
     * @param contract 已经脱敏的错误合同
     * @return 通过官方缓冲区写出的统一 JSON
     */
    private Mono<Void> write(ServerWebExchange exchange, ErrorContract contract) {
        if (contract.status() >= 500) LOG.error("event=http_failure code={}", contract.code());
        try {
            byte[] encoded = json.writeValueAsBytes(ReactiveRequestContext.failure(exchange, contract.code(), contract.message()));
            var response = exchange.getResponse();
            UPSTREAM_HEADERS.forEach(response.getHeaders()::remove);
            response.setStatusCode(HttpStatusCode.valueOf(contract.status()));
            response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
            response.getHeaders().setContentLength(encoded.length);
            return response.writeWith(Mono.just(response.bufferFactory().wrap(encoded)));
        } catch (JsonProcessingException encodingFailure) { return Mono.error(encodingFailure); }
    }

    /**
     * 为过滤链外部恢复发生前的观测提供同一状态分类。
     *
     * @param failure 后续链失败
     * @return 与错误正文一致的固定 HTTP 状态，供外层恢复前的观测终结使用
     */
    static int status(Throwable failure) { return contract(failure).status(); }

    /**
     * 将业务与框架失败收敛为稳定公开合同，不传播底层异常文本。
     *
     * @param failure 不允许公开原文的业务或框架异常
     * @return 只包含公开码、固定文本和状态的错误合同
     */
    private static ErrorContract contract(Throwable failure) {
        if (failure instanceof ApiException application) {
            return new ErrorContract(application.status().value(), application.code(), application.getMessage());
        }
        if (failure instanceof WebExchangeBindException validation) return validation(validation);
        if (failure instanceof ServerWebInputException || failure instanceof HandlerMethodValidationException
                || failure instanceof ConstraintViolationException || failure instanceof IllegalArgumentException
                || failure instanceof DataBufferLimitException) {
            return new ErrorContract(400, "INVALID_ARGUMENT", "请求参数格式错误");
        }
        if (failure instanceof ResponseStatusException status) return responseStatus(status);
        return new ErrorContract(500, "INTERNAL_ERROR", "服务暂时不可用");
    }

    /**
     * 保持原 HTTP 合同的必填及长度校验分类。
     *
     * @param failure 失败的 Bean 字段校验
     * @return 保持必填、长度与其它校验错误的公开合同
     */
    private static ErrorContract validation(WebExchangeBindException failure) {
        String constraint = failure.getFieldError() == null ? null : failure.getFieldError().getCode();
        String code = "NotBlank".equals(constraint) || "NotNull".equals(constraint)
                ? "VALIDATION_REQUIRED" : "Size".equals(constraint) ? "VALIDATION_SIZE" : "INVALID_ARGUMENT";
        return new ErrorContract(400, code, "请求参数不符合约束");
    }

    /**
     * 保留框架状态并使用固定公开文本，避免资源路径进入错误正文。
     *
     * @param failure 官方框架状态异常
     * @return 保留状态而隐藏框架原文的固定错误合同
     */
    private static ErrorContract responseStatus(ResponseStatusException failure) {
        int status = failure.getStatusCode().value();
        if (status == 404) return new ErrorContract(status, "NOT_FOUND", "接口不存在");
        return status < 500 ? new ErrorContract(status, "INVALID_ARGUMENT", "请求参数格式错误")
                : new ErrorContract(status, "INTERNAL_ERROR", "服务暂时不可用");
    }

    /**
     * @param status 错误 HTTP 状态
     * @param code 固定业务错误码
     * @param message 经过脱敏的公开消息
     */
    private record ErrorContract(int status, String code, String message) {}
}
