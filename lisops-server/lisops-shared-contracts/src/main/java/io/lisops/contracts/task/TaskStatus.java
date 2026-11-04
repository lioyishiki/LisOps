package io.lisops.contracts.task;

/** 任务唯一主状态集合；取消请求、审批拒绝和未知结果通过独立事件表达。 */
public enum TaskStatus {
    CREATED, QUEUED, DISPATCHED, RUNNING, SUCCEEDED, FAILED, TIMED_OUT, CANCELLED;

    /**
     * 判断状态是否已经终结，终态不能被迟到回执覆盖。
     * @return 是否为不可逆终态
     */
    public boolean terminal() {
        return this == SUCCEEDED || this == FAILED || this == TIMED_OUT || this == CANCELLED;
    }
}
