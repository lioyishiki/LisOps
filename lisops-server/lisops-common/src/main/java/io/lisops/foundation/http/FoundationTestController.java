package io.lisops.foundation.http;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** 仅在基础测试配置启用的 HTTP 契约夹具，验证参数和异常响应。 */
@Profile("foundation-test")
@RestController
public class FoundationTestController {
    /**
     * 回显经过 Bean 校验的夹具，验证必填和长度错误映射。
     *
     * @param payload 经 Bean 校验的非空受限标签载荷
     * @return 包含通过校验的原标签载荷的统一成功响应
     */
    @PostMapping("/foundation/http/validate")
    public ApiResponse<ValidatedPayload> validate(@Valid @RequestBody ValidatedPayload payload) {
        return ApiResponse.success(payload);
    }

    /**
     * 主动触发业务冲突，用于检查公开错误契约。
     *
     * @throws ApiException 始终抛出合成 CONFLICT 业务错误以验证映射
     */
    @PostMapping("/foundation/http/conflict")
    public void conflict() {
        throw new ApiException("CONFLICT", "数据版本冲突", HttpStatus.CONFLICT);
    }

    /**
     * 抛出带合成敏感内容的异常，用于验证统一响应不会泄露原文。
     *
     * @throws IllegalStateException 始终抛出带合成敏感原文的内部错误以验证脱敏
     */
    @PostMapping("/foundation/http/failure")
    public void failure() {
        throw new IllegalStateException("SELECT synthetic_sql; password=synthetic_secret; third_party_token");
    }

    /**
     * HTTP 校验夹具，只允许非空且最多 32 字符的标签。
     *
     * @param label 需要持久化的基础记录标签
     */
    public record ValidatedPayload(@NotBlank @Size(max = 32) String label) {}
}
