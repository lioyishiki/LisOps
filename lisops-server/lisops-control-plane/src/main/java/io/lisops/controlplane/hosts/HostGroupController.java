package io.lisops.controlplane.hosts;

import io.lisops.foundation.http.ApiResponse;
import io.lisops.foundation.security.RequiresAction;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import java.util.List;
import java.util.UUID;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 提供主机分组维护及按资源授权过滤的成员查询接口。 */
@RestController
@RequestMapping("/api/v1/host-groups")
public class HostGroupController {
    private final HostGroupService service;

    /** 注入分组业务服务，统一成员查询和版本维护。 */
    public HostGroupController(HostGroupService service) { this.service = service; }

    /** 列出分组及当前用户可见的成员数量。 */
    @GetMapping
    @RequiresAction("group:read")
    public ApiResponse<List<HostTypes.Group>> list() { return ApiResponse.success(service.list()); }

    /** 返回指定分组和按主机授权过滤的成员统计。 */
    @GetMapping("/{id}")
    @RequiresAction("group:read")
    public ApiResponse<HostTypes.Group> find(@PathVariable UUID id) { return ApiResponse.success(service.find(id)); }

    /** 分页读取指定分组内当前用户有权限访问的主机。 */
    @GetMapping("/{id}/members")
    @RequiresAction("group:read")
    public ApiResponse<HostTypes.Page<HostTypes.Host>> members(@PathVariable UUID id, @ModelAttribute HostQuery query) {
        return ApiResponse.success(service.members(id, query.filter()));
    }

    /** 校验分组名称后创建分组并记录业务审计。 */
    @PostMapping
    @RequiresAction("group:write")
    public ApiResponse<HostTypes.Group> create(@Valid @RequestBody HostTypes.GroupCreate request) {
        return ApiResponse.success(service.create(request));
    }

    /** 按请求版本更新分组名称，防止覆盖并发修改。 */
    @PutMapping("/{id}")
    @RequiresAction("group:write")
    public ApiResponse<HostTypes.Group> update(@PathVariable UUID id, @Valid @RequestBody HostTypes.GroupUpdate request) {
        return ApiResponse.success(service.update(id, request));
    }

    /** 按版本删除空分组，存在有效成员时拒绝。 */
    @DeleteMapping("/{id}")
    @RequiresAction("group:write")
    public ApiResponse<Void> delete(@PathVariable UUID id, @RequestParam @Min(0) long version) {
        service.delete(id, version);
        return ApiResponse.success(null);
    }
}
