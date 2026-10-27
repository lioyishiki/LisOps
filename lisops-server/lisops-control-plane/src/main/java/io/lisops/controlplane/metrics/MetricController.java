package io.lisops.controlplane.metrics;

import io.lisops.controlplane.identity.SecurityAccess;
import io.lisops.foundation.http.ApiResponse;
import io.lisops.foundation.metrics.MetricCatalog;
import io.lisops.foundation.metrics.MetricTypes;
import io.lisops.foundation.security.RequiresAction;
import java.util.List;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 对浏览器提供目录、受控查询和有限登记，逐请求检查动作与主机资源授权。 */
@RestController
public class MetricController {
    private final SecurityAccess access;
    private final MetricQueryService queries;
    private final MetricDimensionRegistry registry;
    private final MetricJson json;

    /**
     * 注入授权、查询与登记边界。
     * @param access 当前会话权限权威
     * @param queries 已确认 VM 原点查询
     * @param registry 有限采集映射
     * @param json 严格请求解码
     */
    public MetricController(SecurityAccess access,MetricQueryService queries,MetricDimensionRegistry registry,MetricJson json) {
        this.access=access; this.queries=queries; this.registry=registry; this.json=json;
    }

    /**
     * 返回固定目录，不枚举整机设备或产生新采集范围。
     * @return 版本化目录元数据
     */
    @GetMapping("/api/v1/metrics/catalog")
    @RequiresAction("metric:read")
    public ApiResponse<List<MetricCatalog.Definition>> catalog() { return ApiResponse.success(MetricCatalog.all()); }

    /**
     * 查询单个已授权主机的固定系列，不接受任意 MetricQL。
     * @param hostId 明确目标主机
     * @param body 受控查询正文
     * @return 已确认逻辑点及质量提示
     */
    @PostMapping("/api/v1/hosts/{hostId}/metrics/query")
    @RequiresAction("metric:read")
    public ApiResponse<MetricTypes.QueryResult> query(@PathVariable UUID hostId,@RequestBody byte[] body) {
        return ApiResponse.success(queries.queryForHost(hostId,json.read(body,MetricTypes.Query.class)));
    }

    /**
     * 显示授权主机的已批准采集映射，读取不会自动登记设备。
     * @param hostId 目标主机
     * @param agentId 主机下明确探针
     * @return 当前批准映射
     */
    @GetMapping("/api/v1/hosts/{hostId}/metrics/registrations")
    @RequiresAction("metric:read")
    public ApiResponse<List<MetricDimensionRegistry.Registration>> registrations(@PathVariable UUID hostId,@RequestParam UUID agentId) {
        access.requireHost(hostId); return ApiResponse.success(registry.registrations(hostId,agentId));
    }

    /**
     * 显式登记有限别名，变更原映射或超过配额会拒绝。
     * @param hostId 当前授权主机
     * @param body 登记映射正文
     * @return 不可变已批准映射
     */
    @PostMapping("/api/v1/hosts/{hostId}/metrics/registrations")
    @RequiresAction("metric:write")
    public ApiResponse<MetricDimensionRegistry.Registration> register(@PathVariable UUID hostId,@RequestBody byte[] body) {
        access.requireHost(hostId); return ApiResponse.success(registry.register(hostId,json.read(body,MetricDimensionRegistry.Register.class)));
    }

    /**
     * 读取同主机探针实际基数和未决预算。
     * @param hostId 目标主机
     * @param agentId 明确绑定探针
     * @return 不借用应用或共享余量的预算快照
     */
    @GetMapping("/api/v1/hosts/{hostId}/metrics/budget")
    @RequiresAction("metric:read")
    public ApiResponse<MetricDimensionRegistry.Budget> budget(@PathVariable UUID hostId,@RequestParam UUID agentId) {
        access.requireHost(hostId); registry.registrations(hostId,agentId);
        return ApiResponse.success(registry.budget(hostId,agentId));
    }
}
