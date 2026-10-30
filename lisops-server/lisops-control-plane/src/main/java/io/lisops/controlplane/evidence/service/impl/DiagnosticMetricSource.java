package io.lisops.controlplane.evidence.service.impl;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.lisops.contracts.EntityId;
import io.lisops.controlplane.evidence.dto.DiagnosticSource;
import io.lisops.controlplane.evidence.dto.EvidenceTypes;
import io.lisops.controlplane.evidence.validation.EvidenceResponsePolicy;
import io.lisops.controlplane.metrics.service.MetricQueryService;
import org.springframework.stereotype.Component;

/** 诊断指标仅从已授权VM查询读取，快照不成为图表或告警的平行事实源。 */
@Component
public class DiagnosticMetricSource {
    private final MetricQueryService metrics;
    private final ObjectMapper json;

    /**
     * 注入唯一指标来源和冻结编码。
     * @param metrics VM受控查询
     * @param json 快照JSON
     */
    public DiagnosticMetricSource(MetricQueryService metrics,ObjectMapper json) { this.metrics=metrics; this.json=json; }

    /**
     * 指标结果为空时明确证据不足，不把缺失冒充健康。
     * @param hostId 授权主机
     * @param query 类型化指标参数
     * @return 实际VM来源
     * @throws io.lisops.foundation.http.ApiException 参数不符合指标类型合同、当前授权无效，或 VM 来源不可用、没有足够证据
     * @throws org.springframework.dao.DataAccessException 读取当前指标授权或已登记序列失败
     * @throws IllegalArgumentException 真实指标结果无法转换为 JSON 快照
     */
    DiagnosticSource read(EntityId hostId,EvidenceTypes.Query query) {
        if (query.metrics()==null || query.collection()!=null || query.from()!=null || query.to()!=null) throw DiagnosticQueryServiceImpl.invalid();
        var response=metrics.queryForHost(hostId,query.metrics());
        if (response.series().stream().allMatch(series->series.points().isEmpty())) throw EvidenceResponsePolicy.unavailable("METRIC_EVIDENCE_INSUFFICIENT");
        return new DiagnosticSource(hostId,query.metrics().agentId(),EvidenceTypes.Type.METRICS,"victoriametrics",json.valueToTree(response),query.metrics().from(),query.metrics().to());
    }
}
