package io.lisops.controlplane.task.controller;

import io.lisops.contracts.EntityId;
import io.lisops.contracts.task.CommandCatalog;
import io.lisops.controlplane.identity.service.SecurityAccess;
import io.lisops.controlplane.task.dto.TaskDtos;
import io.lisops.controlplane.task.service.TaskService;
import io.lisops.foundation.http.StrictRequestJson;
import io.lisops.foundation.http.ApiResponse;
import io.lisops.foundation.security.RequiresAction;
import jakarta.validation.constraints.*;
import java.util.List;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;

/** 提供受权任务提交、独立审批、取消、人工复核和脱敏证据入口。 */
@RestController
@RequestMapping("/api/v1/tasks")
@Validated
public class TaskController {
    private final TaskService tasks;
    private final StrictRequestJson json;
    private final SecurityAccess access;
    /**
     * 注入用例与严格输入边界。
     * @param tasks 事务任务用例
     * @param json 严格输入
     * @param access 当前权限
     */
    public TaskController(TaskService tasks,StrictRequestJson json,SecurityAccess access) {this.tasks=tasks;this.json=json;this.access=access;}
    /**
     * 查询固定命令目录，不提供任意命令路径。
     * @return 受控目录
     */
    @GetMapping("/catalog") @RequiresAction("task:read")
    public ApiResponse<List<CommandCatalog.Command>> catalog() {access.requireAction("task:read");return ApiResponse.success(CommandCatalog.commands());}
    /**
     * 查询主机授权范围内的任务。
     * @param hostId 可选主机
     * @param page 页码
     * @param size 大小
     * @return 有界任务页
     */
    @GetMapping @RequiresAction("task:read")
    public ApiResponse<TaskDtos.Page<TaskDtos.TaskView>> page(@RequestParam(required=false) EntityId hostId,
            @RequestParam(defaultValue="1") @Min(1) int page,@RequestParam(defaultValue="20") @Min(1) @Max(100) int size) {
        return ApiResponse.success(tasks.page(hostId,page,size));
    }
    /**
     * 创建待审批意图。
     * @param body 严格提交内容
     * @return 新任务或幂等原任务
     */
    @PostMapping @RequiresAction("task:create")
    public ApiResponse<TaskDtos.TaskView> create(@RequestBody byte[] body) {return ApiResponse.success(tasks.create(json.read(body,TaskDtos.Create.class)));}
    /**
     * 查询任务。
     * @param id 身份
     * @return 当前任务
     */
    @GetMapping("/{id}") @RequiresAction("task:read")
    public ApiResponse<TaskDtos.TaskView> find(@PathVariable EntityId id) {return ApiResponse.success(tasks.find(id));}
    /**
     * 独立审批并入队。
     * @param id 身份
     * @param body 当前版本及原因
     * @return 当前任务
     */
    @PostMapping("/{id}/approve") @RequiresAction("task:approve")
    public ApiResponse<TaskDtos.TaskView> approve(@PathVariable EntityId id,@RequestBody byte[] body) {return ApiResponse.success(tasks.approve(id,json.read(body,TaskDtos.Approval.class)));}
    /**
     * 拒绝审批并终结未开始任务。
     * @param id 身份
     * @param body 原因
     * @return 当前任务
     */
    @PostMapping("/{id}/reject") @RequiresAction("task:approve")
    public ApiResponse<TaskDtos.TaskView> reject(@PathVariable EntityId id,@RequestBody byte[] body) {return ApiResponse.success(tasks.reject(id,json.read(body,TaskDtos.Approval.class)));}
    /**
     * 请求取消，派发后须等可信终止。
     * @param id 身份
     * @param body 原因
     * @return 当前任务
     */
    @PostMapping("/{id}/cancel") @RequiresAction("task:cancel")
    public ApiResponse<TaskDtos.TaskView> cancel(@PathVariable EntityId id,@RequestBody byte[] body) {return ApiResponse.success(tasks.cancel(id,json.read(body,TaskDtos.Cancel.class)));}
    /**
     * 记录复核结论，不重执行。
     * @param id 身份
     * @param body 结论
     * @return 当前任务
     */
    @PostMapping("/{id}/review") @RequiresAction("task:review")
    public ApiResponse<TaskDtos.TaskView> review(@PathVariable EntityId id,@RequestBody byte[] body) {return ApiResponse.success(tasks.review(id,json.read(body,TaskDtos.Review.class)));}
    /**
     * 查询追加事件。
     * @param id 身份
     * @return 时间线
     */
    @GetMapping("/{id}/events") @RequiresAction("task:read")
    public ApiResponse<List<TaskDtos.Event>> events(@PathVariable EntityId id) {return ApiResponse.success(tasks.events(id));}
    /**
     * 读取有界脱敏输出。
     * @param id 身份
     * @param afterSequence 排他游标
     * @return 最多一百块
     */
    @GetMapping("/{id}/output") @RequiresAction("task:read")
    public ApiResponse<List<TaskDtos.OutputChunk>> output(@PathVariable EntityId id,@RequestParam(defaultValue="-1") @Min(-1) long afterSequence) {
        return ApiResponse.success(tasks.output(id,afterSequence));
    }
}
