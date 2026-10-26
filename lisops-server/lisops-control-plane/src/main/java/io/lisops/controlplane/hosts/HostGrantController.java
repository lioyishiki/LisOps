package io.lisops.controlplane.hosts;

import io.lisops.foundation.http.ApiResponse;
import io.lisops.foundation.security.RequiresAction;
import jakarta.validation.Valid;
import java.util.List;
import java.util.UUID;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 提供主机资源授权的查询、创建和撤销接口。 */
@RestController
@RequestMapping("/api/v1/hosts/{hostId}/grants")
public class HostGrantController {
    private final HostGrantService service;

    /** 注入主机授权服务，避免 HTTP 层直接维护权限数据。 */
    public HostGrantController(HostGrantService service) { this.service = service; }

    /** 列出指定主机在当前恢复代际的授权记录。 */
    @GetMapping
    @RequiresAction("host:grant")
    public ApiResponse<List<HostTypes.Grant>> list(@PathVariable UUID hostId) { return ApiResponse.success(service.list(hostId)); }

    /** 为指定主机创建用户或角色授权，服务层核对授权目标和资源范围。 */
    @PostMapping
    @RequiresAction("host:grant")
    public ApiResponse<HostTypes.Grant> create(@PathVariable UUID hostId, @Valid @RequestBody HostTypes.GrantCreate request) {
        return ApiResponse.success(service.create(hostId, request));
    }

    /** 撤销指定主机授权，并使受影响账户重新读取权限。 */
    @DeleteMapping("/{grantId}")
    @RequiresAction("host:grant")
    public ApiResponse<Void> delete(@PathVariable UUID hostId, @PathVariable UUID grantId) {
        service.delete(hostId, grantId);
        return ApiResponse.success(null);
    }
}
