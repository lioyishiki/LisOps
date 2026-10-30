package io.lisops.apigateway.browser;

import io.lisops.contracts.EntityId;
import io.lisops.foundation.http.ApiException;
import java.net.URI;
import java.time.Duration;
import org.springframework.http.HttpStatus;

/** 集中定义官方代理外的项目期限、字节预算及公开失败语义。 */
final class GatewayPolicies {
    /** 项目策略仅供同包官方扩展使用，不创建独立实例。 */
    private GatewayPolicies() {}

    /**
     * 总期限包括发现、连接、响应头及完整正文读取。
     *
     * @param uri 当前请求原始地址
     * @return 合成、普通或诊断接口的绝对调用期限
     */
    static Duration deadline(URI uri) {
        String path = uri.getPath();
        if (path.equals("/foundation/ai/diagnose")) return Duration.ofSeconds(3);
        return path.contains("/evidence") || path.endsWith("/diagnostic-query")
                ? Duration.ofSeconds(13) : Duration.ofSeconds(5);
    }

    /**
     * 空流与恰好预算可通过；只有规范雪花实体的精确指标路径获得 16 MiB 预算。
     *
     * @param uri 当前请求原始地址
     * @return 响应对外提交前允许完整预读的最大实际字节数
     */
    static int maximumResponse(URI uri) {
        String path = uri.getPath();
        if (path.equals("/foundation/ai/diagnose")) return 262144;
        String prefix = "/api/v1/hosts/";
        String suffix = "/metrics/query";
        if (!path.startsWith(prefix) || !path.endsWith(suffix)
                || path.length() <= prefix.length() + suffix.length()) return 1048576;
        try {
            EntityId.parse(path.substring(prefix.length(), path.length() - suffix.length()));
            return 16777216;
        } catch (IllegalArgumentException invalidIdentity) {
            return 1048576;
        }
    }

    /** @return 不泄露发现地址、上游正文或失败阶段的固定路由错误 */
    static ApiException unavailable() {
        return new ApiException("ROUTE_UNAVAILABLE", "服务暂时不可用", HttpStatus.SERVICE_UNAVAILABLE);
    }

    /** @return 正文或查询串超过预算时保持既有公开合同的参数错误 */
    static ApiException oversizedRequest() {
        return new ApiException("INVALID_ARGUMENT", "请求超过大小限制", HttpStatus.BAD_REQUEST);
    }
}
