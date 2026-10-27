package io.lisops.foundation.health;

import io.lisops.foundation.http.ApiResponse;
import io.lisops.foundation.http.RequestContext;
import io.lisops.foundation.registry.ServiceRegistry;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** 提供存活、就绪及受内部身份保护的依赖诊断接口。 */
@RestController
public class HealthController {
    private final ReadinessState readiness;
    private final ServiceRegistry registry;
    /**
     * 注入依赖就绪聚合器和服务注册状态。
     *
     * @param readiness 按服务角色聚合依赖状态的组件
     * @param registry 按当前环境注册及发现健康服务实例的组件
     */
    public HealthController(ReadinessState readiness, ServiceRegistry registry) {
        this.readiness = readiness; this.registry = registry;
    }

    /**
     * 表示进程仍可处理请求，不触发任何外部依赖操作。
     *
     * @return 固定 UP 存活结果的统一成功信封，不检查外部依赖
     */
    @GetMapping("/livez")
    public ApiResponse<?> live() { return ApiResponse.success(Map.of("status", "UP")); }

    /**
     * 依据依赖快照返回就绪或降级；关键依赖未就绪时返回 HTTP 503。
     *
     * @return 关键依赖失败返回 503，否则返回 200 及 UP 或 DEGRADED 状态
     */
    @GetMapping("/readyz")
    public ResponseEntity<ApiResponse<?>> ready() {
        String status = readiness.status();
        if (!status.equals("DOWN")) return ResponseEntity.ok(ApiResponse.success(Map.of("status", status)));
        var context = RequestContext.current();
        ApiResponse<?> unavailable = new ApiResponse<>("DEPENDENCY_UNAVAILABLE", "依赖尚未就绪",
                Map.of("status", "DOWN"), context.requestId(), context.traceId());
        return ResponseEntity.status(503).body(unavailable);
    }

    /**
     * 返回依赖状态快照与服务发现固定错误码，不输出连接秘密。
     *
     * @return 依赖状态不可变快照及固定服务注册错误码的成功信封
     */
    @GetMapping("/internal/diagnostics")
    public ApiResponse<?> diagnostics() {
        return ApiResponse.success(Map.of("dependencies", readiness.diagnosticStates(), "registryCode", registry.failureCode()));
    }
}
