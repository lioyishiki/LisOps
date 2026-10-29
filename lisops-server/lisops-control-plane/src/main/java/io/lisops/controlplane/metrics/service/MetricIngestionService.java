package io.lisops.controlplane.metrics.service;

import io.lisops.foundation.metrics.MetricTypes;

/** 定义原始指标写入与逐点确认裁决的调用合同，执行与事务由实现承担。 */
public interface MetricIngestionService {

    /**
     * 校验批次身份后逐点处理，未知状态或数据库故障不会产生成功回执。
     * @param request 当前机器连接上下文和有界采样
     * @return 与输入一一对应的部分成功回执
     */
    MetricTypes.Ack ingest(MetricTypes.Ingest request);
}
