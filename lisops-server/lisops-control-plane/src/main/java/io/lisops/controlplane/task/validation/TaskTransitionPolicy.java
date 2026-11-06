package io.lisops.controlplane.task.validation;

import io.lisops.contracts.task.TaskStatus;
import io.lisops.foundation.http.ApiException;
import org.springframework.http.HttpStatus;

/** 明确任务状态允许边，迟到消息不能反转终态。 */
public final class TaskTransitionPolicy {
    /** 禁止实例化状态规则。 */
    private TaskTransitionPolicy() {}
    /**
     * 校验状态边。
     * @param from 原状态
     * @param to 目标状态
     */
    public static void require(TaskStatus from, TaskStatus to) {
        boolean allowed = !from.terminal() && (to == TaskStatus.TIMED_OUT || to == TaskStatus.CANCELLED
                || from == TaskStatus.CREATED && to == TaskStatus.QUEUED
                || from == TaskStatus.QUEUED && to == TaskStatus.DISPATCHED
                || from == TaskStatus.DISPATCHED && to == TaskStatus.RUNNING
                || from == TaskStatus.RUNNING && (to == TaskStatus.SUCCEEDED || to == TaskStatus.FAILED)
                || from == TaskStatus.DISPATCHED && to == TaskStatus.FAILED);
        if (!allowed) throw new ApiException("TASK_STATE_CONFLICT", "任务状态不允许此变更", HttpStatus.CONFLICT);
    }
}
