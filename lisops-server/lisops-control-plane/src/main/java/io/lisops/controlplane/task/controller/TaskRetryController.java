package io.lisops.controlplane.task.controller;

import io.lisops.contracts.EntityId;
import io.lisops.controlplane.task.dto.TaskDtos;
import io.lisops.controlplane.task.service.TaskRetryService;
import io.lisops.foundation.http.ApiResponse;
import io.lisops.foundation.http.StrictRequestJson;
import io.lisops.foundation.security.RequiresAction;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 接收显式安全重试申请，禁止在浏览器侧自行修改命令或恢复原终态。 */
@RestController
@RequestMapping("/api/v1/tasks")
public class TaskRetryController {
    private final TaskRetryService retries;
    private final StrictRequestJson json;

    /**
     * 注入保守申请用例与全局严格正文校验。
     *
     * @param retries 安全重试事务
     * @param json 重复及未知字段校验
     */
    public TaskRetryController(TaskRetryService retries, StrictRequestJson json) {
        this.retries=retries; this.json=json;
    }

    /**
     * 创建新的待审批任务，原任务的终态保持不变。
     *
     * @param id 可信终止的原任务身份
     * @param body 版本、新幂等键与原因
     * @return 新任务状态
     */
    @PostMapping("/{id}/retry")
    @RequiresAction("task:create")
    public ApiResponse<TaskDtos.TaskView> retry(@PathVariable EntityId id, @RequestBody byte[] body) {
        return ApiResponse.success(retries.retry(id, json.read(body, TaskDtos.Retry.class)));
    }
}
