package io.lisops.taskworker.execution.service;

/** 处理已持久收件箱，不把网络发送当作进程执行证据。 */
public interface TaskDispatchService {
    /** 领取有界待处理项并向控制面重新获取权威派发决定。 */
    void dispatchDue();
}
