package io.lisops.controlplane.metrics.service.impl;

import io.lisops.contracts.EntityId;
import io.lisops.controlplane.metrics.repository.MetricReceiptRepository;
import io.lisops.controlplane.metrics.service.MetricDimensionRegistry;
import io.lisops.foundation.http.ApiException;
import io.lisops.foundation.metrics.MetricTypes;
import java.time.Instant;
import java.util.HashSet;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/** 冻结受控查询预算，浏览器没有提交任意 MetricQL、标签正则或跨主机 selector 的入口。 */
@Component
public class MetricQueryPolicy {
    private final MetricDimensionRegistry registry;
    private final MetricReceiptRepository receipts;

    /**
     * 注入登记权威与数据库时间。
     * @param registry 受权主机的有限维度
     * @param receipts 权威接收元数据
     */
    public MetricQueryPolicy(MetricDimensionRegistry registry,MetricReceiptRepository receipts) { this.registry=registry; this.receipts=receipts; }

    /**
     * 在访问 VM 前完整验证窗口、步长、输出和系列预算。
     * @param hostId 当前明确授权主机
     * @param query 外部类型化查询
     * @return 已裁去最多五秒传输抖动的七天边界查询，不允许读取保留期外的值
     * @throws ApiException 请求超预算或存在无权系列
     */
    public MetricTypes.Query validate(EntityId hostId,MetricTypes.Query query) {
        if (query==null || query.agentId()==null || query.series()==null || query.series().isEmpty() || query.series().size()>20
                || query.from()==null || query.to()==null || query.aggregation()==null || query.stepSeconds()<15 || query.stepSeconds()>3600) throw rejected("METRIC_QUERY_INVALID");
        Instant now=receipts.databaseNow();
        query=retainedWindow(query,now);
        if (!query.from().isBefore(query.to()) || query.to().isAfter(now.plusSeconds(120))
                || java.time.Duration.between(query.from(),query.to()).toMillis()>604800000L) throw rejected("METRIC_QUERY_WINDOW_INVALID");
        long width=query.to().toEpochMilli()-query.from().toEpochMilli();
        if (query.aggregation()!=MetricTypes.Aggregation.RAW && (width-1)/(query.stepSeconds()*1000L)+1>2000) throw rejected("METRIC_QUERY_OUTPUT_LIMIT");
        var unique=new HashSet<MetricTypes.Series>();
        for (var series:query.series()) {
            if (!unique.add(series)) throw rejected("METRIC_QUERY_DUPLICATE_SERIES");
            try { registry.requireRegistered(hostId,query.agentId(),series); }
            catch (IllegalArgumentException invalid) { throw rejected("METRIC_QUERY_SERIES_INVALID"); }
        }
        return query;
    }

    /**
     * 浏览器发送最近七天时网络传输会越过保留边界，只有小幅偏移允许裁短。
     * @param query 已通过基本结构检查的窗口
     * @param now 同次数据库当前时间
     * @return 起点永远不早于本次保留边界的查询
     */
    private static MetricTypes.Query retainedWindow(MetricTypes.Query query,Instant now) {
        Instant cutoff=now.minusSeconds(604800);
        if (!query.from().isBefore(cutoff)) return query;
        if (query.from().isBefore(cutoff.minusSeconds(5))) throw rejected("METRIC_QUERY_WINDOW_INVALID");
        return new MetricTypes.Query(query.agentId(),query.series(),cutoff,query.to(),query.stepSeconds(),query.aggregation());
    }

    /**
     * 规则登记复用相同目录及绑定权威，避免额外查询服务依赖。
     * @param hostId 当前授权主机
     * @param agentId 明确绑定探针
     * @param series 固定目录系列
     */
    public void validateSeries(EntityId hostId,EntityId agentId,MetricTypes.Series series) { registry.requireRegistered(hostId,agentId,series); }

    /**
     * 生成缩小查询范围的固定错误，不回显表达式。
     * @param reason 固定错误码
     * @return 请求错误
     */
    static ApiException rejected(String reason) { return new ApiException(reason,"指标查询不符合目录或预算，请缩小时间范围或系列数量",HttpStatus.BAD_REQUEST); }
}
