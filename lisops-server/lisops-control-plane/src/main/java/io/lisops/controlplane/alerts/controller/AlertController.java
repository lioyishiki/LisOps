package io.lisops.controlplane.alerts.controller;

import io.lisops.contracts.EntityId;
import io.lisops.controlplane.alerts.dto.AlertTypes;
import io.lisops.controlplane.alerts.service.AlertDeliveryService;
import io.lisops.controlplane.alerts.service.AlertEvidenceService;
import io.lisops.controlplane.alerts.service.AlertQueryService;
import io.lisops.controlplane.alerts.service.AlertRuleService;
import io.lisops.foundation.http.ApiResponse;
import io.lisops.foundation.security.RequiresAction;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.util.List;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 提供规则维护、告警查询、人工确认和站内通知入口。 */
@RestController
@RequestMapping("/api/v1")
@Validated
public class AlertController {
    private final AlertRuleService rules;
    private final AlertQueryService alerts;
    private final AlertEvidenceService evidence;
    private final AlertDeliveryService delivery;
    /**
     * 注入规则和告警用例。
     * @param rules 规则维护
     * @param alerts 告警查询与确认
     * @param evidence 时间线与VM复查窗口
     * @param delivery 人工恢复有限投递
     */
    public AlertController(AlertRuleService rules,AlertQueryService alerts,AlertEvidenceService evidence,AlertDeliveryService delivery) {
        this.rules=rules; this.alerts=alerts; this.evidence=evidence; this.delivery=delivery;
    }
    /**
     * 查询授权主机的规则。
     * @param hostId 可选主机过滤
     * @return 当前规则
     * @throws io.lisops.foundation.http.ApiException 当前会话、告警读取动作或过滤主机授权无效
     * @throws org.springframework.dao.DataAccessException 对应业务查询、写入或实时授权的数据库操作失败
     * @throws IllegalStateException 规则或变更内容损坏，或无法完成固定 JSON 编码
     */
    @GetMapping("/alert-rules") @RequiresAction("alert:read")
    public ApiResponse<List<AlertTypes.Rule>> rules(@RequestParam(required=false) EntityId hostId) { return ApiResponse.success(rules.list(hostId)); }
    /**
     * 创建阈值规则。
     * @param request 已约束的规则请求
     * @return 新规则
     * @throws io.lisops.foundation.http.ApiException 当前写权限或主机授权无效，或阈值、迟滞区间、指标序列不合法
     * @throws org.springframework.dao.DataAccessException 对应业务查询、写入或实时授权的数据库操作失败
     * @throws IllegalStateException 规则或变更内容损坏，或无法完成固定 JSON 编码
     */
    @PostMapping("/alert-rules") @RequiresAction("alert:write")
    public ApiResponse<AlertTypes.Rule> create(@Valid @RequestBody AlertTypes.RuleRequest request) { return ApiResponse.success(rules.create(request)); }
    /**
     * 按版本替换规则配置。
     * @param id 规则标识
     * @param request 新配置
     * @return 新版本规则
     * @throws io.lisops.foundation.http.ApiException 当前授权无效，或规则不存在、版本冲突、配置非法、固定指标序列发生变化
     * @throws org.springframework.dao.DataAccessException 对应业务查询、写入或实时授权的数据库操作失败
     * @throws IllegalStateException 规则或变更内容损坏，或无法完成固定 JSON 编码
     */
    @PutMapping("/alert-rules/{id}") @RequiresAction("alert:write")
    public ApiResponse<AlertTypes.Rule> update(@PathVariable EntityId id,@Valid @RequestBody AlertTypes.RuleRequest request) { return ApiResponse.success(rules.update(id,request)); }
    /**
     * 停止并逻辑删除规则。
     * @param id 规则标识
     * @param version 当前版本
     * @return 空成功响应
     * @throws io.lisops.foundation.http.ApiException 当前写权限或主机授权无效，或规则不存在、已删除、版本冲突
     * @throws org.springframework.dao.DataAccessException 对应业务查询、写入或实时授权的数据库操作失败
     * @throws IllegalStateException 持久化规则维度无法解码
     */
    @DeleteMapping("/alert-rules/{id}") @RequiresAction("alert:write")
    public ApiResponse<Void> delete(@PathVariable EntityId id,@RequestParam @Min(0) long version) { rules.delete(id,version); return ApiResponse.success(null); }
    /**
     * 分页查看当前可见告警。
     * @param hostId 可选主机
     * @param status 可选状态
     * @param page 页码
     * @param size 页大小
     * @return 告警页
     * @throws io.lisops.foundation.http.ApiException 当前会话、告警读取动作或过滤主机授权无效
     * @throws org.springframework.dao.DataAccessException 对应业务查询、写入或实时授权的数据库操作失败
     */
    @GetMapping("/alerts") @RequiresAction("alert:read")
    public ApiResponse<AlertTypes.Page<AlertTypes.Alert>> page(@RequestParam(required=false) EntityId hostId,
            @RequestParam(required=false) AlertTypes.Status status,@RequestParam(defaultValue="1") @Min(1) @Max(100000) int page,
            @RequestParam(defaultValue="20") @Min(1) @Max(100) int size) {
        return ApiResponse.success(alerts.page(new AlertTypes.Filter(hostId,status,page,size)));
    }
    /**
     * 查看告警详情。
     * @param id 告警标识
     * @return 告警事实
     * @throws io.lisops.foundation.http.ApiException 当前读取动作或所属主机授权无效，或指定告警不存在
     * @throws org.springframework.dao.DataAccessException 对应业务查询、写入或实时授权的数据库操作失败
     */
    @GetMapping("/alerts/{id}") @RequiresAction("alert:read")
    public ApiResponse<AlertTypes.Alert> find(@PathVariable EntityId id) { return ApiResponse.success(alerts.find(id)); }
    /**
     * 读取告警历史规则、事件时间线和有界VM复查窗口。
     * @param id 告警标识
     * @return 时间线与VM引用
     * @throws io.lisops.foundation.http.ApiException 当前读取动作或所属主机授权无效，或指定告警不存在
     * @throws org.springframework.dao.DataAccessException 对应业务查询、写入或实时授权的数据库操作失败
     * @throws IllegalStateException 规则或变更内容损坏，或无法完成固定 JSON 编码
     */
    @GetMapping("/alerts/{id}/evidence") @RequiresAction("alert:read")
    public ApiResponse<AlertTypes.Detail> evidence(@PathVariable EntityId id) { return ApiResponse.success(evidence.detail(id)); }
    /**
     * 人工确认当前告警，不声明故障已恢复。
     * @param id 告警标识
     * @return 当前告警
     * @throws io.lisops.foundation.http.ApiException 当前确认动作或所属主机授权无效，或指定告警不存在
     * @throws org.springframework.dao.DataAccessException 对应业务查询、写入或实时授权的数据库操作失败
     */
    @PostMapping("/alerts/{id}/acknowledge") @RequiresAction("alert:acknowledge")
    public ApiResponse<AlertTypes.Alert> acknowledge(@PathVariable EntityId id) { return ApiResponse.success(alerts.acknowledge(id)); }
    /**
     * 为耗尽的发布/消费项恢复有限预算，不改变告警生命周期。
     * @param id 当前告警周期
     * @return 恢复事件计数
     * @throws io.lisops.foundation.http.ApiException 当前写动作或所属主机授权无效，或指定告警不存在
     * @throws org.springframework.dao.DataAccessException 对应业务查询、写入或实时授权的数据库操作失败
     */
    @PostMapping("/alerts/{id}/delivery-retry") @RequiresAction("alert:write")
    public ApiResponse<AlertTypes.RetryResult> retry(@PathVariable EntityId id) { return ApiResponse.success(delivery.retry(id)); }
    /**
     * 查看本用户站内通知。
     * @param page 页码
     * @param size 页大小
     * @return 当前通知页
     * @throws io.lisops.foundation.http.ApiException 当前会话或告警读取动作授权无效
     * @throws org.springframework.dao.DataAccessException 对应业务查询、写入或实时授权的数据库操作失败
     */
    @GetMapping("/notifications") @RequiresAction("alert:read")
    public ApiResponse<AlertTypes.Page<AlertTypes.Notification>> notifications(@RequestParam(defaultValue="1") @Min(1) @Max(100000) int page,
            @RequestParam(defaultValue="20") @Min(1) @Max(100) int size) { return ApiResponse.success(alerts.notifications(page,size)); }
}
