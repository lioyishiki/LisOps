package io.lisops.controlplane.hosts.controller;

import io.lisops.contracts.EntityId;
import io.lisops.controlplane.hosts.dto.HostQuery;
import io.lisops.controlplane.hosts.dto.HostTypes;
import io.lisops.controlplane.hosts.service.HostGroupService;
import io.lisops.foundation.http.ApiResponse;
import io.lisops.foundation.security.RequiresAction;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import java.util.List;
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

    /**
     * 注入分组业务服务，统一成员查询和版本维护。
     *
     * @param service 分组维护与成员查询服务
     */
    public HostGroupController(HostGroupService service) { this.service = service; }

    /**
     * 列出分组及当前用户可见的成员数量。
     *
     * @return 成功响应，其中 data 为全部分组及调用者可见成员数；没有分组时为空列表
     */
    @GetMapping
    @RequiresAction("group:read")
    public ApiResponse<List<HostTypes.Group>> list() { return ApiResponse.success(service.list()); }

    /**
     * 返回指定分组和按主机授权过滤的成员统计。
     *
     * @param id 目标主机分组的唯一标识
     * @return 成功响应，其中 data 为分组公开资料及当前用户可见的有效成员数
     */
    @GetMapping("/{id}")
    @RequiresAction("group:read")
    public ApiResponse<HostTypes.Group> find(@PathVariable EntityId id) { return ApiResponse.success(service.find(id)); }

    /**
     * 分页读取指定分组内当前用户有权限访问的主机。
     *
     * @param id 目标主机分组的唯一标识
     * @param query 由 Spring MVC 绑定的主机分页及组合过滤参数
     * @return 成功响应，其中 data 为显式主机授权范围内的当前页资产及过滤总数
     */
    @GetMapping("/{id}/members")
    @RequiresAction("group:read")
    public ApiResponse<HostTypes.Page<HostTypes.Host>> members(@PathVariable EntityId id, @ModelAttribute HostQuery query) {
        return ApiResponse.success(service.members(id, query.filter()));
    }

    /**
     * 校验分组名称后创建分组并记录业务审计。
     *
     * @param request 需要创建的分组名称
     * @return 成功响应，其中 data 为分组公开资料及当前用户可见的有效成员数
     */
    @PostMapping
    @RequiresAction("group:write")
    public ApiResponse<HostTypes.Group> create(@Valid @RequestBody HostTypes.GroupCreate request) {
        return ApiResponse.success(service.create(request));
    }

    /**
     * 按请求版本更新分组名称，防止覆盖并发修改。
     *
     * @param id 目标主机分组的唯一标识
     * @param request 待保存分组名称及调用方读取到的版本
     * @return 成功响应，其中 data 为分组公开资料及当前用户可见的有效成员数
     */
    @PutMapping("/{id}")
    @RequiresAction("group:write")
    public ApiResponse<HostTypes.Group> update(@PathVariable EntityId id, @Valid @RequestBody HostTypes.GroupUpdate request) {
        return ApiResponse.success(service.update(id, request));
    }

    /**
     * 按版本删除空分组，存在有效成员时拒绝。
     *
     * @param id 目标主机分组的唯一标识
     * @param version 调用方读取到的乐观锁版本，更新时必须仍然匹配
     * @return 操作成功响应，其中 data 为 null
     */
    @DeleteMapping("/{id}")
    @RequiresAction("group:write")
    public ApiResponse<Void> delete(@PathVariable EntityId id, @RequestParam @Min(0) long version) {
        service.delete(id, version);
        return ApiResponse.success(null);
    }
}
