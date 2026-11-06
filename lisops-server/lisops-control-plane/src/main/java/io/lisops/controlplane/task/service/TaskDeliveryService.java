package io.lisops.controlplane.task.service;

import io.lisops.contracts.EntityId;
import io.lisops.controlplane.task.dto.TaskDtos;

/** 管理有限重试耗尽后的人工消息恢复，不生成新任务或新执行attempt。 */
public interface TaskDeliveryService {
    /**
     * 修复拓扑后重新开启控制面未发布原事件的有限发布周期，不能恢复 Worker 待处置记录。
     * @param id 原任务
     * @param request 版本与原因
     * @return 当前任务
     */
    TaskDtos.TaskView resume(EntityId id,TaskDtos.Approval request);
}
