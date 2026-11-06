package io.lisops.controlplane.task.service;

import io.lisops.contracts.EntityId;
import io.lisops.contracts.task.TaskTransportTypes;

/** 内部Worker与网关的持久执行合同，消息确认不代表执行成功。 */
public interface TaskExecutionService {
    /**
     * 持久占位后返回同attempt派发，离线不占位。
     * @param request 原事件
     * @return 派发或延后原因
     */
    TaskTransportTypes.ClaimResponse claim(TaskTransportTypes.ClaimRequest request);
    /**
     * 校验完整连接并持久保存回执。
     * @param report 可信网关上下文
     * @return 持久接收结果
     */
    TaskTransportTypes.ReportResponse report(TaskTransportTypes.Report report);
    /**
     * 截止终结保留未知副作用事实。
     * @param taskId 已到期任务
     */
    void expire(EntityId taskId);
}
