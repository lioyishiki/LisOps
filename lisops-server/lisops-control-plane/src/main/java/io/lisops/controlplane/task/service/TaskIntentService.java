package io.lisops.controlplane.task.service;

import io.lisops.contracts.EntityId;
import io.lisops.controlplane.task.dto.ScheduledTaskIntent;
import io.lisops.controlplane.task.dto.TaskDtos;
import java.util.Set;

/** 调度器复用用户任务的事务意图，不新建执行通道。 */
public interface TaskIntentService {
    /**
     * 加入调用方事务创建已批准只读任务。
     * @param intent 已批准的固定来源
     * @return 新任务
     */
    TaskDtos.TaskView createScheduled(ScheduledTaskIntent intent);
    /**
     * 核对任务已终结且执行已确认释放，供巡检派发与活动占位清理统一判断。
     * @param taskId 任务标识
     * @return 仅任务处于终态、执行已释放且无需人工复核时允许释放活动占位
     */
    boolean executionReleased(EntityId taskId);
    /**
     * 调度前复验实际创建人，禁止借调度器身份越权。
     * @param ownerId 创建人
     * @param hostIds 主机
     * @param generation 原始代际
     */
    void requireOwner(EntityId ownerId, Set<EntityId> hostIds, String generation);
    /**
     * 后台复验独立审批人。
     * @param approverId 审批人
     * @param hostIds 主机
     * @param generation 可信代际
     */
    void requireApprover(EntityId approverId, Set<EntityId> hostIds, String generation);
}
