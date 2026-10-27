package io.lisops.controlplane.metrics;

import io.lisops.controlplane.identity.SecurityAccess;
import io.lisops.foundation.metrics.MetricCatalog;
import io.lisops.foundation.metrics.MetricTypes;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import org.springframework.stereotype.Service;

/** 提供重新授权的图表入口及内部告警只读接口，数值始终来自 VM 原点。 */
@Service
public class MetricQueryService {
    private final SecurityAccess access;
    private final MetricQueryPolicy policy;
    private final MetricConfirmedReader reader;

    /**
     * 组合授权、固定查询合同及确认原点读取职责。
     * @param access 每次请求实时授权
     * @param policy 固定预算策略
     * @param reader 确认过滤后的真实数值读取
     */
    public MetricQueryService(SecurityAccess access,MetricQueryPolicy policy,MetricConfirmedReader reader) {
        this.access=access; this.policy=policy; this.reader=reader;
    }

    /**
     * 后台固定系列读取窗，不接受用户表达式。
     * @param hostId 目标主机
     * @param agentId 主机当前探针
     * @param series 固定登记系列
     * @param from 包含起点
     * @param to 不包含终点
     */
    public record ReadWindow(UUID hostId,UUID agentId,List<MetricTypes.Series> series,Instant from,Instant to) {}

    /**
     * VM 读回并经 PG CONFIRMED 过滤的逻辑点，不持久化数值副本。
     * @param series 固定目录系列
     * @param collectedAt 采样 UTC 毫秒
     * @param value VM 原始数值
     * @param firstReceivedAt 首次接收时刻
     * @param sampleAgeMs 首次采样年龄
     * @param firstConfirmedAt 首次确认提交时间
     * @param quality 不可变首次质量
     */
    public record ConfirmedPoint(MetricTypes.Series series,long collectedAt,double value,Instant firstReceivedAt,long sampleAgeMs,
                                 Instant firstConfirmedAt,Set<String> quality) {
        /**
         * 确认延迟也计入有效年龄，禁止十分钟后确认的历史点补发实时告警。
         * @return 无补传/时钟异常且首次可查年龄不超过三十秒时为 true
         */
        public boolean realtimeEligible() {
            return quality.equals(Set.of("GOOD")) && firstConfirmedAt!=null
                    && !firstConfirmedAt.isBefore(firstReceivedAt)
                    && sampleAgeMs+Duration.between(firstReceivedAt,firstConfirmedAt).toMillis()<=30000;
        }
    }

    /**
     * 供浏览器和冻结证据调用，执行前后都重新校验动作与主机授权。
     * @param hostId 明确主机
     * @param query 类型化受控查询
     * @return 先确认过滤、再去重、最后聚合的图表
     */
    public MetricTypes.QueryResult queryForHost(UUID hostId,MetricTypes.Query query) {
        authorize(hostId);
        MetricTypes.Query effective=policy.validate(hostId,query);
        ReadWindow window=new ReadWindow(hostId,effective.agentId(),effective.series(),effective.from(),effective.to());
        List<MetricQualityJoiner.Joined> joined=reader.read(window);
        List<MetricTypes.SeriesResult> seriesResults=new ArrayList<>();
        Instant now=reader.databaseNow();
        for (int index=0;index<effective.series().size();index++) {
            var series=effective.series().get(index); var joinedSeries=joined.get(index);
            var points=aggregate(joinedSeries.points(),effective);
            MetricTypes.ChartPoint latest=joinedSeries.points().stream().filter(ConfirmedPoint::realtimeEligible)
                    .filter(point->point.collectedAt()<=now.toEpochMilli() && point.collectedAt()>=now.minusSeconds(60).toEpochMilli())
                    .max(java.util.Comparator.comparingLong(ConfirmedPoint::collectedAt)).map(MetricQueryService::chart).orElse(null);
            Set<String> missing=new HashSet<>(reader.missingReasons(window,series));
            if (joinedSeries.unconfirmed()>0) missing.add("SOURCE_GAP");
            seriesResults.add(new MetricTypes.SeriesResult(series,MetricCatalog.require(series.metric()).unit(),points,joinedSeries.unconfirmed(),latest,Set.copyOf(missing)));
        }
        authorize(hostId);
        return new MetricTypes.QueryResult(List.copyOf(seriesResults),604800,false);
    }

    /**
     * 告警内部入口仍验证绑定、目录和预算，只返回 VM 已确认逻辑原点。
     * @param window 固定主机、系列和半开窗口
     * @return 已确认且去重的原始点，调用方再按实时质量和评估水位筛选
     */
    public List<ConfirmedPoint> confirmed(ReadWindow window) {
        var effective=policy.validate(window.hostId(),new MetricTypes.Query(window.agentId(),window.series(),window.from(),window.to(),15,MetricTypes.Aggregation.RAW));
        return reader.read(new ReadWindow(window.hostId(),window.agentId(),window.series(),effective.from(),effective.to()))
                .stream().flatMap(series->series.points().stream()).toList();
    }

    /**
     * 规则创建等边界复用纯登记检查，不访问 VM。
     * @param hostId 已授权主机
     * @param agentId 明确探针
     * @param series 固定目录系列
     */
    public void validateSeries(UUID hostId,UUID agentId,MetricTypes.Series series) { policy.validateSeries(hostId,agentId,series); }

    /**
     * 只对非空逻辑桶聚合，不把物理重传计入均值、计数或和。
     * @param points 已确认去重原点
     * @param query 固定聚合参数
     * @return 最多两千个真实点或非空桶
     */
    static List<MetricTypes.ChartPoint> aggregate(List<ConfirmedPoint> points,MetricTypes.Query query) {
        if (query.aggregation()==MetricTypes.Aggregation.RAW) {
            if (points.size()>2000) throw MetricQueryPolicy.rejected("METRIC_QUERY_OUTPUT_LIMIT");
            return points.stream().map(MetricQueryService::chart).toList();
        }
        TreeMap<Long,List<ConfirmedPoint>> buckets=new TreeMap<>();
        for (var point:points) {
            long timestamp=query.from().toEpochMilli()+(point.collectedAt()-query.from().toEpochMilli())/(query.stepSeconds()*1000L)*(query.stepSeconds()*1000L);
            buckets.computeIfAbsent(timestamp,ignored->new ArrayList<>()).add(point);
        }
        if (buckets.size()>2000) throw MetricQueryPolicy.rejected("METRIC_QUERY_OUTPUT_LIMIT");
        return buckets.entrySet().stream().map(bucket->bucket(bucket.getKey(),bucket.getValue(),query.aggregation())).toList();
    }

    /**
     * 以明确白名单计算一个逻辑桶，并保留所有来源质量。
     * @param timestamp 桶起点
     * @param points 有序逻辑点
     * @param aggregation 白名单聚合
     * @return 单桶统计
     */
    private static MetricTypes.ChartPoint bucket(long timestamp,List<ConfirmedPoint> points,MetricTypes.Aggregation aggregation) {
        var stream=points.stream().mapToDouble(ConfirmedPoint::value);
        double measurement=switch (aggregation) {
            case AVG->stream.average().orElseThrow(); case MIN->stream.min().orElseThrow(); case MAX->stream.max().orElseThrow();
            case SUM->stream.sum(); case COUNT->points.size(); case LAST->points.getLast().value();
            case RAW->throw new IllegalArgumentException("RAW does not aggregate");
        };
        if (!Double.isFinite(measurement)) throw MetricQueryPolicy.rejected("METRIC_AGGREGATE_OVERFLOW");
        Set<String> qualities=new HashSet<>(); for (var point:points) qualities.addAll(point.quality());
        return new MetricTypes.ChartPoint(timestamp,measurement,Set.copyOf(qualities),points.size());
    }

    /**
     * 构造单个真实原点的图表表示。
     * @param point 已确认逻辑点
     * @return 不包含内部摘要的单点
     */
    private static MetricTypes.ChartPoint chart(ConfirmedPoint point) { return new MetricTypes.ChartPoint(point.collectedAt(),point.value(),point.quality(),1); }

    /**
     * 读前及交付前都实时检查，阻止撤权后利用慢 VM 响应取回数据。
     * @param hostId 明确目标主机
     */
    private void authorize(UUID hostId) { access.requireAction("metric:read"); access.requireHost(hostId); }
}
