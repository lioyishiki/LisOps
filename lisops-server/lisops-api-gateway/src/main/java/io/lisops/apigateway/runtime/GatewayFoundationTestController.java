package io.lisops.apigateway.runtime;

import io.lisops.foundation.http.ApiException;
import io.lisops.foundation.http.ApiResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ServerWebExchange;

/** 仅在基础测试配置中公开响应式 HTTP 参数与异常契约夹具。 */
@Profile("foundation-test")
@RestController
public final class GatewayFoundationTestController {
    /**
     * 回显已经通过 Bean 必填及长度校验的夹具，验证响应式 HTTP 参数合同。
     *
     * @param payload 经过必填及长度校验的标签
     * @param exchange 当前请求
     * @return 通过验证的原始业务载荷
     */
    @PostMapping("/foundation/http/validate")
    public ApiResponse<ValidatedPayload> validate(@Valid @RequestBody ValidatedPayload payload, ServerWebExchange exchange) {
        return ReactiveRequestContext.success(exchange, payload);
    }

    /** @throws ApiException 始终抛出合成冲突用于验证固定公开错误 */
    @PostMapping("/foundation/http/conflict")
    public void conflict() { throw new ApiException("CONFLICT", "数据版本冲突", HttpStatus.CONFLICT); }

    /** @throws IllegalStateException 始终抛出包含合成敏感值的异常用于验证脱敏 */
    @PostMapping("/foundation/http/failure")
    public void failure() {
        throw new IllegalStateException("SELECT synthetic_sql; password=synthetic_secret; third_party_token");
    }

    /** @param label 必填且最多 32 字符的基础夹具标签 */
    public record ValidatedPayload(@NotBlank @Size(max = 32) String label) {}
}
