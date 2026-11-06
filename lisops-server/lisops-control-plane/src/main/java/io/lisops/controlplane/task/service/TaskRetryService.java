package io.lisops.controlplane.task.service;

import io.lisops.contracts.EntityId;
import io.lisops.controlplane.task.dto.TaskDtos;

/** 将已可信终止的只读任务作为新意图申请，禁止隐式重跑未知进程。 */
public interface TaskRetryService {
    /**
     * 复制已核验的不可变执行内容并创建待独立审批的新任务。
     *
     * @param id 已终态的原任务身份
     * @param request 原版本、新幂等键和申请原因
     * @return 新待审批任务或相同申请已创建的任务
     */
    TaskDtos.TaskView retry(EntityId id, TaskDtos.Retry request);
}
