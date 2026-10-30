package io.lisops.controlplane.metrics.service;

import io.lisops.contracts.EntityId;
import io.lisops.controlplane.metrics.dto.MetricQueryTypes.ConfirmedPoint;
import io.lisops.controlplane.metrics.dto.MetricQueryTypes.ReadWindow;
import io.lisops.foundation.metrics.MetricTypes;
import java.util.List;

/** 定义授权图表查询和内部确认原点读取的调用合同，执行与事务由实现承担。 */
public interface MetricQueryService {

    /**
     * 供浏览器和冻结证据调用，执行前后都重新校验动作与主机授权。
     * @param hostId 明确主机
     * @param query 类型化受控查询
     * @return 先确认过滤、再去重、最后聚合的图表
     */
    MetricTypes.QueryResult queryForHost(EntityId hostId,MetricTypes.Query query);

    /**
     * 告警内部入口仍验证绑定、目录和预算，只返回 VM 已确认逻辑原点。
     * @param window 固定主机、系列和半开窗口
     * @return 已确认且去重的原始点，调用方再按实时质量和评估水位筛选
     */
    List<ConfirmedPoint> confirmed(ReadWindow window);

    /**
     * 规则创建等边界复用纯登记检查，不访问 VM。
     * @param hostId 已授权主机
     * @param agentId 明确探针
     * @param series 固定目录系列
     */
    void validateSeries(EntityId hostId,EntityId agentId,MetricTypes.Series series);
}
