package io.lisops.controlplane.metrics.service;

import io.lisops.foundation.metrics.MetricTypes;

/** 定义探针丢弃摘要的独立确认的调用合同，执行与事务由实现承担。 */
public interface MetricDiscardService {

    /**
     * 去重及代际校验通过后仅确认摘要已经持久接收。
     * @param request 当前机器连接与摘要
     * @return 摘要回执，不能用于 STORED 计数
     */
    MetricTypes.DiscardAck receive(MetricTypes.DiscardIngest request);
}
