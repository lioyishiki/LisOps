package io.lisops.controlplane.task.controller;

import io.lisops.contracts.EntityId;
import io.lisops.controlplane.task.dto.TaskDtos;
import io.lisops.controlplane.task.service.TaskDeliveryService;
import io.lisops.foundation.http.ApiResponse;
import io.lisops.foundation.http.StrictRequestJson;
import io.lisops.foundation.security.RequiresAction;
import org.springframework.web.bind.annotation.*;

/** 提供原任务消息的人工恢复入口，不把发布恢复解释为新执行申请。 */
@RestController
@RequestMapping("/api/v1/tasks")
public class TaskDeliveryController {
    private final TaskDeliveryService delivery;
    private final StrictRequestJson json;
    /**
     * 注入有限恢复事务和严格输入。
     * @param delivery 恢复用例
     * @param json 输入合同
     */
    public TaskDeliveryController(TaskDeliveryService delivery,StrictRequestJson json) {this.delivery=delivery;this.json=json;}
    /**
     * 修复消息拓扑后恢复同eventId。
     * @param id 原任务
     * @param body 版本和原因
     * @return 当前任务
     */
    @PostMapping("/{id}/delivery/retry") @RequiresAction("task:approve")
    public ApiResponse<TaskDtos.TaskView> resume(@PathVariable EntityId id,@RequestBody byte[] body) {
        return ApiResponse.success(delivery.resume(id,json.read(body,TaskDtos.Approval.class)));
    }
}
