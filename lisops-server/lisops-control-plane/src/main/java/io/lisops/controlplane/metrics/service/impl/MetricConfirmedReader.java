package io.lisops.controlplane.metrics.service.impl;

import io.lisops.controlplane.metrics.dto.MetricPointTypes;
import io.lisops.controlplane.metrics.dto.MetricQueryTypes;
import io.lisops.controlplane.metrics.integration.VmMetricsClient;
import io.lisops.controlplane.metrics.repository.MetricReceiptRepository;
import io.lisops.controlplane.metrics.validation.MetricPointIdentity;
import io.lisops.foundation.http.ApiException;
import io.lisops.foundation.metrics.MetricTypes;
import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/** 将唯一数值源与无值确认账连接，在共享原始预算内产出逻辑点。 */
@Component
public class MetricConfirmedReader {
    private final MetricReceiptRepository receipts;
    private final VmMetricsClient vm;
    private final MetricQualityJoiner quality;

    /**
     * 连接真正共同参与读取的存储与去重职责，不引入泛化依赖容器。
     * @param receipts 无值确认和可用性元数据
     * @param vm 唯一数值事实源
     * @param quality 确认过滤与逻辑点去重
     */
    public MetricConfirmedReader(MetricReceiptRepository receipts,VmMetricsClient vm,MetricQualityJoiner quality) {
        this.receipts=receipts; this.vm=vm; this.quality=quality;
    }

    /**
     * 一次有界导出涵盖全部系列，共享两秒、十六 MiB 和十万物理记录预算。
     * @param window 已通过授权、目录和范围验证的查询
     * @return 与请求系列顺序一致的确认结果
     */
    public List<MetricQualityJoiner.Joined> read(MetricQueryTypes.ReadWindow window) {
        List<MetricPointTypes.SeriesKey> canonical=window.series().stream()
                .map(series->MetricPointIdentity.series(window.hostId(),window.agentId(),series)).toList();
        try {
            var originals=vm.read(new VmMetricsClient.Read(canonical,window.from().toEpochMilli(),window.to().toEpochMilli()));
            return join(window,canonical,originals);
        } catch (IOException unavailable) {
            if ("METRIC_RAW_RECORD_LIMIT".equals(unavailable.getMessage()) || "HTTP_RESPONSE_TOO_LARGE".equals(unavailable.getMessage())) throw MetricQueryPolicy.rejected("METRIC_RAW_RESPONSE_LIMIT");
            throw new ApiException("METRIC_SOURCE_UNAVAILABLE","指标源不可用或原始响应超过预算，请缩小范围后重试",HttpStatus.SERVICE_UNAVAILABLE);
        }
    }

    /**
     * PG 元数据同样共享请求预算，先确认过滤后再做逻辑去重。
     * @param window 明确时间窗口
     * @param canonical 固定规范系列
     * @param originals VM 实际物理原点
     * @return 每个系列的逻辑结果
     */
    private List<MetricQualityJoiner.Joined> join(MetricQueryTypes.ReadWindow window,List<MetricPointTypes.SeriesKey> canonical,
                                                 List<VmMetricsClient.RawPoint> originals) {
        List<MetricQualityJoiner.Joined> joined=new ArrayList<>();
        long metadataCount=0;
        for (int index=0;index<canonical.size();index++) {
            var series=canonical.get(index);
            var metadata=receipts.window(series.key(),window.from().toEpochMilli(),window.to().toEpochMilli());
            metadataCount+=metadata.size();
            if (metadataCount>100000) throw MetricQueryPolicy.rejected("METRIC_RAW_RECORD_LIMIT");
            joined.add(quality.join(window.series().get(index),originals.stream().filter(point->point.labels().equals(series.labels())).toList(),metadata));
        }
        return joined;
    }

    /**
     * 读取与确认账同源的当前数据库时刻，用于实时可见性判断。
     * @return 当前 clock_timestamp
     */
    public Instant databaseNow() { return receipts.databaseNow(); }

    /**
     * 查询窗口内最新无值不可用原因，不从失败中合成数值。
     * @param window 明确主机和时间范围
     * @param series 目录固定系列
     * @return 零或一个固定原因
     */
    public Set<String> missingReasons(MetricQueryTypes.ReadWindow window,MetricTypes.Series series) {
        return receipts.unavailableReasons(MetricPointIdentity.series(window.hostId(),window.agentId(),series).key(),
                window.from().toEpochMilli(),window.to().toEpochMilli());
    }
}
