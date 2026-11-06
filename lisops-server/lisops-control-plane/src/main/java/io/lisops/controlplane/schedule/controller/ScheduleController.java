package io.lisops.controlplane.schedule.controller;

import io.lisops.contracts.EntityId;
import io.lisops.controlplane.schedule.dto.ScheduleDtos;
import io.lisops.controlplane.schedule.service.SchedulePlanService;
import io.lisops.foundation.http.ApiResponse;
import io.lisops.foundation.http.StrictRequestJson;
import io.lisops.foundation.security.RequiresAction;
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

/** 提供计划与独立触发历史入口；权限与事务继续由服务用例裁决。 */
@RestController
@RequestMapping("/api/v1/schedules")
@Validated
public class ScheduleController {
    private final SchedulePlanService plans;
    private final StrictRequestJson json;
    /** 注入浏览器用例合同。 @param plans 计划维护与审批 */
    public ScheduleController(SchedulePlanService plans,StrictRequestJson json) { this.plans=plans; this.json=json; }
    /** 查询授权范围计划。 @return 有界计划列表 */
    @GetMapping @RequiresAction("task:read")
    public ApiResponse<List<ScheduleDtos.Plan>> list() { return ApiResponse.success(plans.list()); }
    /** 新建默认停用配置。 @param request 固定计划内容 @return 新计划 */
    @PostMapping @RequiresAction("task:create")
    public ApiResponse<ScheduleDtos.Plan> create(@RequestBody byte[] body) { return ApiResponse.success(plans.create(json.read(body,ScheduleDtos.PlanWrite.class))); }
    /** 读取计划与版本。 @param id 计划 @return 当前配置 */
    @GetMapping("/{id}") @RequiresAction("task:read")
    public ApiResponse<ScheduleDtos.Plan> find(@PathVariable EntityId id) { return ApiResponse.success(plans.find(id)); }
    /** CAS改版并撤销旧许可。 @param id 计划 @param request 新配置 @return 新版本 */
    @PutMapping("/{id}") @RequiresAction("task:create")
    public ApiResponse<ScheduleDtos.Plan> update(@PathVariable EntityId id,@RequestBody byte[] body) { return ApiResponse.success(plans.update(id,json.read(body,ScheduleDtos.PlanWrite.class))); }
    /** 明确目标状态启停。 @param id 计划 @param request 当前版本与目标 @return 计划 */
    @PutMapping("/{id}/enabled") @RequiresAction("task:create")
    public ApiResponse<ScheduleDtos.Plan> enabled(@PathVariable EntityId id,@RequestBody byte[] body) { return ApiResponse.success(plans.enabled(id,json.read(body,ScheduleDtos.Enable.class))); }
    /** 软删除不删除历史。 @param id 计划 @param version 当前版本 @return 空成功数据 */
    @DeleteMapping("/{id}") @RequiresAction("task:create")
    public ApiResponse<Void> delete(@PathVariable EntityId id,@RequestParam @Min(0) long version) { plans.delete(id,version); return ApiResponse.success(null); }
    /** 只读预览五次。 @param request Cron及时区 @return UTC及带offset本地时间 */
    @PostMapping("/preview") @RequiresAction("task:read")
    public ApiResponse<ScheduleDtos.Preview> preview(@RequestBody byte[] body) { return ApiResponse.success(plans.preview(json.read(body,ScheduleDtos.PreviewRequest.class))); }
    /** 独立审批精确快照。 @param id 计划 @param request 有限许可 @return 批准事实 */
    @PostMapping("/{id}/approvals") @RequiresAction("task:approve")
    public ApiResponse<ScheduleDtos.Approval> approve(@PathVariable EntityId id,@RequestBody byte[] body) { return ApiResponse.success(plans.approve(id,json.read(body,ScheduleDtos.ApprovalRequest.class))); }
    /** 查询审批与失效事实。 @param id 计划 @return 审批历史 */
    @GetMapping("/{id}/approvals") @RequiresAction("task:read")
    public ApiResponse<List<ScheduleDtos.Approval>> approvals(@PathVariable EntityId id) { return ApiResponse.success(plans.approvals(id)); }
    /** 分页查询真实触发决策。 @param id 计划 @param page 页码 @param size 有界页大小 @return 历史 */
    @GetMapping("/{id}/runs") @RequiresAction("task:read")
    public ApiResponse<ScheduleDtos.RunPage> runs(@PathVariable EntityId id,
            @RequestParam(defaultValue="1") @Min(1) @Max(100000) int page,
            @RequestParam(defaultValue="20") @Min(1) @Max(100) int size) { return ApiResponse.success(plans.runs(id,page,size)); }
}
