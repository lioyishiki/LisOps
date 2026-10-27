package io.lisops.controlplane.metrics;

import io.lisops.foundation.http.ApiException;
import io.lisops.foundation.metrics.MetricCatalog;
import io.lisops.foundation.metrics.MetricTypes;
import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/** 执行 PG 预留、VM 写入/原点核对、期限 CAS 和逐点回执，允许批次部分成功。 */
@Service
public class MetricIngestionService {
    private static final Set<String> UNAVAILABLE_REASONS=Set.of(
            "UNAVAILABLE","INSUFFICIENT_SAMPLE","COLLECTOR_BUSY","COLLECTOR_TIMEOUT","COLLECTOR_PANIC",
            "COLLECTOR_UNAVAILABLE","MAPPING_CHANGED","DISK_FILESYSTEM_REJECTED","NETWORK_IDENTITY_UNAVAILABLE",
            "UNSUPPORTED","COUNTER_RESET");
    private final MetricIdentityGuard identities;
    private final MetricReceiptRepository receipts;
    private final VmMetricsClient vm;
    private final MetricOriginVerifier origins;

    /**
     * 组合连接权威、无值账和原点读写边界。
     * @param identities 当前身份及路由权威
     * @param receipts 无值接收状态
     * @param vm 唯一数值写入源
     * @param origins 精确原点核验
     */
    public MetricIngestionService(MetricIdentityGuard identities,MetricReceiptRepository receipts,
                                  VmMetricsClient vm,MetricOriginVerifier origins) {
        this.identities=identities; this.receipts=receipts; this.vm=vm; this.origins=origins;
    }

    /**
     * 校验批次身份后逐点处理，未知状态或数据库故障不会产生成功回执。
     * @param request 当前机器连接上下文和有界采样
     * @return 与输入一一对应的部分成功回执
     */
    public MetricTypes.Ack ingest(MetricTypes.Ingest request) {
        identities.requireCurrent(request);
        if (request.samples()==null || request.samples().isEmpty() || request.samples().size()>200) throw invalid("METRIC_BATCH_INVALID");
        List<MetricTypes.PointAck> acknowledgements=new ArrayList<>();
        long deadline=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(2);
        for (var sample:request.samples()) {
            acknowledgements.add(System.nanoTime()<deadline ? receive(request,sample) : ack(sample,MetricTypes.AckStatus.RETRY,"METRIC_BATCH_BUDGET_EXHAUSTED"));
        }
        // 身份撤销或连接替换后不交付旧连接成功回执；已提交点仍可由合法当前身份重试核对。
        identities.requireCurrent(request);
        return new MetricTypes.Ack(List.copyOf(acknowledgements));
    }

    /**
     * 对单点失败做明确分类，数据库异常保留探针有界重试责任。
     * @param request 可信连接上下文
     * @param sample 单个外部观测
     * @return 明确单点回执
     */
    private MetricTypes.PointAck receive(MetricTypes.Ingest request,MetricTypes.Sample sample) {
        try { return store(request,sample); }
        catch (IllegalArgumentException rejected) { audit(request,sample,"METRIC_INPUT_INVALID"); return ack(sample,MetricTypes.AckStatus.REJECTED,"METRIC_INPUT_INVALID"); }
        catch (ApiException rejected) {
            audit(request,sample,rejected.code());
            return ack(sample,rejected.status().value()==429 ? MetricTypes.AckStatus.RETRY : MetricTypes.AckStatus.REJECTED,rejected.code());
        }
        catch (DataAccessException unavailable) { return ack(sample,MetricTypes.AckStatus.RETRY,"METRIC_METADATA_UNAVAILABLE"); }
    }

    /**
     * 只在仍处重传窗且未确认时重写，任何成功必须已经完成确认提交。
     * @param request 可信连接上下文
     * @param sample 单点观测
     * @return 单点持久状态
     */
    private MetricTypes.PointAck store(MetricTypes.Ingest request,MetricTypes.Sample sample) {
        validate(sample);
        var series=new MetricTypes.Series(sample.metric(),sample.dimensions());
        Instant received=receipts.databaseNow();
        MetricReceiptRepository.validateTimestamp(sample.collectedAt(),received);
        if (sample.availability()==MetricTypes.Availability.UNAVAILABLE) {
            receipts.recordUnavailable(request,sample);
            return ack(sample,MetricTypes.AckStatus.UNAVAILABLE,sample.reason());
        }
        var point=MetricPointIdentity.point(MetricPointIdentity.series(request.hostId(),request.agentId(),series),sample.collectedAt());
        var receipt=receipts.reserve(new MetricReceiptRepository.Reserve(request,sample.sampleId(),series,point,
                MetricPointIdentity.contentHash(point,sample.value()),sample.sampleAgeMs()));
        if (!receipt.status().equals("PENDING")) { receipts.recordAvailable(receipt); return terminal(sample,receipt); }
        try {
            identities.requireCurrent(request);
            // 时限判断先取数据库当前时间；在途 HTTP 可能迟到写入，但迟到结果永远不能越过确认 CAS。
            if (receipts.databaseNow().isBefore(receipt.retryUntil())) vm.write(point,sample.value());
            return check(sample,receipt);
        } catch (IOException unavailable) {
            receipts.schedule(receipt,"VM_UNREADABLE","UNKNOWN");
            return ack(sample,MetricTypes.AckStatus.RETRY,"VM_UNREADABLE");
        }
    }

    /**
     * 精确读回后提交 CAS，期限恰界和并发状态改变均重新读取持久裁决。
     * @param sample 单点关联
     * @param receipt 检查前版本
     * @return 成功、暂缓或永久拒绝
     * @throws IOException VM 原点不能核验
     */
    private MetricTypes.PointAck check(MetricTypes.Sample sample,MetricReceiptRepository.Receipt receipt) throws IOException {
        var outcome=origins.verify(receipt);
        if (outcome==MetricOriginVerifier.Outcome.MATCH) receipts.confirm(receipt);
        else if (outcome==MetricOriginVerifier.Outcome.CONFLICT) receipts.rejectConflict(receipt);
        else receipts.schedule(receipt,"VM_ABSENT_AT_CHECK","ABSENT_AT_CHECK");
        var current=receipts.find(receipt.point().key()).getFirst();
        receipts.recordAvailable(current);
        return current.status().equals("PENDING") ? ack(sample,MetricTypes.AckStatus.RETRY,current.reason()) : terminal(sample,current);
    }

    /**
     * 映射已提交终态，PENDING 不得进入该方法。
     * @param sample 当前关联
     * @param receipt 不可逆终态
     * @return 只有 CONFIRMED 对应 STORED
     */
    private static MetricTypes.PointAck terminal(MetricTypes.Sample sample,MetricReceiptRepository.Receipt receipt) {
        return ack(sample,receipt.status().equals("CONFIRMED") ? MetricTypes.AckStatus.STORED : MetricTypes.AckStatus.REJECTED,receipt.reason());
    }

    /**
     * 校验外部观测的有限数值、单位域和不可用语义。
     * @param sample 外部单点
     * @throws IllegalArgumentException 非法数值、时间、目录或可用性组合
     */
    private static void validate(MetricTypes.Sample sample) {
        if (sample==null || sample.sampleId()==null || sample.availability()==null || sample.collectedAt()<=0 || sample.sampleAgeMs()<0 || sample.sampleAgeMs()>86400000) throw new IllegalArgumentException("METRIC_SAMPLE_INVALID");
        var definition=MetricCatalog.validate(new MetricTypes.Series(sample.metric(),sample.dimensions()));
        if (sample.availability()==MetricTypes.Availability.UNAVAILABLE) {
            if (sample.value()!=null || sample.reason()==null || !UNAVAILABLE_REASONS.contains(sample.reason())) throw new IllegalArgumentException("METRIC_UNAVAILABLE_INVALID");
        } else if (sample.reason()!=null || sample.value()==null || !Double.isFinite(sample.value()) || sample.value()<definition.minimum() || sample.value()>definition.maximum()) throw new IllegalArgumentException("METRIC_VALUE_INVALID");
    }

    /**
     * 使用真正首次接收时刻计算质量，避免独立查询与入库之间的边界偏差。
     * @param collectedAt 采样 UTC 毫秒
     * @param sampleAgeMs 单调采样年龄
     * @param received 数据库首次接收时刻
     * @return 固定质量集合
     */
    static Set<String> quality(long collectedAt,long sampleAgeMs,Instant received) {
        Set<String> quality=new LinkedHashSet<>();
        long estimated=received.toEpochMilli()-sampleAgeMs-collectedAt;
        if (Math.abs(estimated)>120000) quality.add("CLOCK_SKEW");
        if (collectedAt>received.toEpochMilli()) quality.add("CLOCK_AHEAD");
        if (sampleAgeMs>30000) quality.add("BACKFILL");
        if (quality.isEmpty()) quality.add("GOOD");
        return Set.copyOf(quality);
    }

    /**
     * 构造不包含原值或内部摘要的回执。
     * @param sample 采样关联
     * @param status 明确回执状态
     * @param reason 固定原因
     * @return 单点回执
     */
    private static MetricTypes.PointAck ack(MetricTypes.Sample sample,MetricTypes.AckStatus status,String reason) {
        return new MetricTypes.PointAck(sample==null ? null : sample.sampleId(),status,reason);
    }

    /**
     * 拒绝审计失败不伪造持久成功，固定日志保留审计不可用事实。
     * @param request 可信身份上下文
     * @param sample 可空单点输入
     * @param reason 固定原因
     */
    private void audit(MetricTypes.Ingest request,MetricTypes.Sample sample,String reason) {
        try { receipts.auditInput(request.agentId(),sample==null ? null : sample.sampleId(),reason); }
        catch (DataAccessException unavailable) { org.slf4j.LoggerFactory.getLogger(MetricIngestionService.class).warn("metric.audit.failed reason=METADATA_UNAVAILABLE"); }
    }

    /**
     * 返回固定输入错误。
     * @param reason 固定原因码
     * @return 请求异常
     */
    private static ApiException invalid(String reason) { return new ApiException(reason,"指标批次无效",HttpStatus.BAD_REQUEST); }
}
