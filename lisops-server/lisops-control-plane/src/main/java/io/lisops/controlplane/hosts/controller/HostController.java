package io.lisops.controlplane.hosts.controller;

import io.lisops.contracts.EntityId;
import io.lisops.controlplane.hosts.dto.HostQuery;
import io.lisops.controlplane.hosts.dto.HostTypes;
import io.lisops.controlplane.hosts.service.HostService;
import io.lisops.foundation.http.ApiResponse;
import io.lisops.foundation.security.RequiresAction;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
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

/** 提供受动作权限保护的主机资产查询、维护和批量分组接口。 */
@RestController
@RequestMapping("/api/v1/hosts")
public class HostController {
    private final HostService service;

    /**
     * 注入资产业务服务，由服务统一落实事务和资源授权。
     *
     * @param service 主机资产业务服务
     */
    public HostController(HostService service) { this.service = service; }

    /**
     * 接收主机过滤参数，返回已授权资源范围内的主机分页。
     *
     * @param query 由 Spring MVC 绑定的主机分页及组合过滤参数
     * @return 成功响应，其中 data 为显式主机授权范围内的当前页资产及过滤总数
     */
    @GetMapping
    @RequiresAction("host:read")
    public ApiResponse<HostTypes.Page<HostTypes.Host>> page(@ModelAttribute HostQuery query) {
        return ApiResponse.success(service.page(query.filter()));
    }

    /**
     * 读取指定主机详情，服务层继续检查资源授权。
     *
     * @param id 目标探针的唯一标识
     * @return 成功响应，其中 data 为未删除主机的公开资产资料、分组归属及当前版本
     */
    @GetMapping("/{id}")
    @RequiresAction("host:read")
    public ApiResponse<HostTypes.Host> find(@PathVariable EntityId id) { return ApiResponse.success(service.find(id)); }

    /**
     * 校验请求并创建主机资产与创建者显式授权。
     *
     * @param request 需要创建的资产标识、地址、平台和可选分组
     * @return 成功响应，其中 data 为未删除主机的公开资产资料、分组归属及当前版本
     */
    @PostMapping
    @RequiresAction("host:write")
    public ApiResponse<HostTypes.Host> create(@Valid @RequestBody HostTypes.HostCreate request) {
        return ApiResponse.success(service.create(request));
    }

    /**
     * 根据请求版本更新主机，冲突由服务层统一返回。
     *
     * @param id 目标探针的唯一标识
     * @param request 需要替换的资产资料及调用方读取到的版本
     * @return 成功响应，其中 data 为未删除主机的公开资产资料、分组归属及当前版本
     */
    @PutMapping("/{id}")
    @RequiresAction("host:write")
    public ApiResponse<HostTypes.Host> update(@PathVariable EntityId id, @Valid @RequestBody HostTypes.HostUpdate request) {
        return ApiResponse.success(service.update(id, request));
    }

    /**
     * 按版本逻辑删除主机并释放分组成员关系。
     *
     * @param id 目标探针的唯一标识
     * @param version 调用方读取到的乐观锁版本，更新时必须仍然匹配
     * @return 操作成功响应，其中 data 为 null
     */
    @DeleteMapping("/{id}")
    @RequiresAction("host:write")
    public ApiResponse<Void> delete(@PathVariable EntityId id, @RequestParam @Min(0) long version) {
        service.delete(id, version);
        return ApiResponse.success(null);
    }

    /**
     * 校验批量请求后在同一事务内调整全部主机分组。
     *
     * @param request 包含全部目标主机版本和目标分组的批量请求
     * @return 操作成功响应，其中 data 为 null
     */
    @PostMapping("/batch-group")
    @RequiresAction("host:write")
    public ApiResponse<Void> assignGroup(@Valid @RequestBody HostTypes.BatchGroup request) {
        service.assignGroup(request);
        return ApiResponse.success(null);
    }
}
