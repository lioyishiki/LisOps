package io.lisops.controlplane.task.service;

import io.lisops.controlplane.task.dto.TaskRow;

/** 派发前按持久来源复验定时审批，业务实现由调度模块提供而不复制计划规则。 */
public interface TaskSourceAuthorization {
    /**
     * 校验不可变plan/version/run/host/hash及有限审批。
     * @param task 已锁定的任务原意图
     */
    void requireDispatch(TaskRow task);
}
