package io.lisops.controlplane.task.service;

import io.lisops.contracts.EntityId;
import io.lisops.controlplane.task.dto.TaskDtos;
import java.util.List;

/** 用户任务用例；权限与事务由实现协调，不从控制器访问数据库。 */
public interface TaskService {
    /**
     * 提交待独立审批的执行意图。
     * @param request 严格任务输入
     * @return 原幂等任务或新任务
     */
    TaskDtos.TaskView create(TaskDtos.Create request);
    /**
     * 查询有权任务。
     * @param id 任务标识
     * @return 当前任务
     */
    TaskDtos.TaskView find(EntityId id);
    /**
     * 查询授权范围内任务。
     * @param hostId 可选主机
     * @param page 页码
     * @param size 大小
     * @return 任务页
     */
    TaskDtos.Page<TaskDtos.TaskView> page(EntityId hostId, int page, int size);
    /**
     * 独立审批后原子写队列意图。
     * @param id 任务标识
     * @param request 审批输入
     * @return 当前任务
     */
    TaskDtos.TaskView approve(EntityId id, TaskDtos.Approval request);
    /**
     * 拒绝审批并确认未开始的取消。
     * @param id 任务标识
     * @param request 审批输入
     * @return 当前任务
     */
    TaskDtos.TaskView reject(EntityId id, TaskDtos.Approval request);
    /**
     * 请求取消，已派发任务等待可信终止。
     * @param id 任务标识
     * @param request 取消输入
     * @return 当前任务
     */
    TaskDtos.TaskView cancel(EntityId id, TaskDtos.Cancel request);
    /**
     * 追加人工复核结论。
     * @param id 任务标识
     * @param request 复核输入
     * @return 当前任务
     */
    TaskDtos.TaskView review(EntityId id, TaskDtos.Review request);
    /**
     * 查询追加事件。
     * @param id 任务标识
     * @return 最多五百条事件
     */
    List<TaskDtos.Event> events(EntityId id);
    /**
     * 查询脱敏输出。
     * @param id 任务标识
     * @param afterSequence 输出游标
     * @return 最多一百块
     */
    List<TaskDtos.OutputChunk> output(EntityId id, long afterSequence);
}
