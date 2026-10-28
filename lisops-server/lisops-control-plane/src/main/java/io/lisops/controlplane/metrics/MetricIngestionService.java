package io.lisops.controlplane.metrics;

import io.lisops.foundation.http.ApiException;
import io.lisops.foundation.metrics.MetricCatalog;
import io.lisops.foundation.metrics.MetricTypes;
import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionException;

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
        List<Prepared> prepared=prepareBatch(request);
        var pending=prepared.stream().filter(point->point.receipt()!=null).toList();
        BatchCheck checked=writeAndVerify(request,pending);
        Confirmations confirmations=confirmMatches(pending,checked);
        List<MetricTypes.PointAck> acknowledgements=prepared.stream().map(point->resolve(point,checked,confirmations)).toList();
        // 身份撤销或连接替换后不交付旧连接成功回执；已提交点仍可由合法当前身份重试核对。
        identities.requireCurrent(request);
        return new MetricTypes.Ack(List.copyOf(acknowledgements));
    }

    /**
     * 匹配点每二十个合并一次短事务，事务失败的整组保留重试责任。
     * @param pending 已预留的有界批次
     * @param checked VM 原始点核验结果
     * @return 各点已提交状态及数据库不可用的组
     */
    private Confirmations confirmMatches(List<Prepared> pending,BatchCheck checked) {
        if (checked.failure()!=null) return new Confirmations(Map.of(),Set.of());
        Map<String,MetricReceiptRepository.Receipt> matched=new LinkedHashMap<>();
        for (var point:pending) if (checked.outcomes().get(point.receipt().point().key())==MetricOriginVerifier.Outcome.MATCH)
            matched.putIfAbsent(point.receipt().point().key(),point.receipt());
        var snapshots=new ArrayList<>(matched.values());
        Map<String,MetricReceiptRepository.Receipt> committed=new LinkedHashMap<>();
        Set<String> unavailable=new LinkedHashSet<>();
        for (int offset=0;offset<snapshots.size();offset+=20) {
            var chunk=snapshots.subList(offset,Math.min(offset+20,snapshots.size()));
            try { for (var receipt:receipts.confirmBatch(chunk)) committed.put(receipt.point().key(),receipt); }
            catch (DataAccessException | TransactionException failed) { for (var receipt:chunk) unavailable.add(receipt.point().key()); }
        }
        return new Confirmations(Map.copyOf(committed),Set.copyOf(unavailable));
    }

    /**
     * 每组开始检查两秒前缀预算，已开始的一组最多预留二十点，避免逐点同步提交。
     * @param request 可信连接上下文及最多二百点
     * @return 保留输入顺序的未决点或立即回执
     */
    private List<Prepared> prepareBatch(MetricTypes.Ingest request) {
        List<Prepared> prepared=new ArrayList<>();
        long deadline=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(2);
        for (int offset=0;offset<request.samples().size();offset+=20) {
            var samples=request.samples().subList(offset,Math.min(offset+20,request.samples().size()));
            if (System.nanoTime()>=deadline) {
                for (var sample:samples) prepared.add(completed(sample,MetricTypes.AckStatus.RETRY,"METRIC_BATCH_BUDGET_EXHAUSTED"));
            } else {
                var candidates=samples.stream().map(sample->candidate(request,sample)).toList();
                prepared.addAll(reserveCandidates(request,candidates));
            }
        }
        return prepared;
    }

    /**
     * 边界校验失败仍逐点审计，合法点才进入有界数据库预留。
     * @param request 可信连接上下文
     * @param sample 单个外部观测
     * @return 合法预留请求或立即回执
     */
    private Candidate candidate(MetricTypes.Ingest request,MetricTypes.Sample sample) {
        try { return reservation(request,sample); }
        catch (IllegalArgumentException | ApiException | DataAccessException failed) {
            return new Candidate(sample,null,preparationFailure(request,sample,failed));
        }
    }

    /**
     * 预计算严格原始摘要；不可用观测独立记录，不创建数值接收身份。
     * @param request 可信连接上下文
     * @param sample 单点观测
     * @return 尚未提交的预留请求或已记录的不可用回执
     */
    private Candidate reservation(MetricTypes.Ingest request,MetricTypes.Sample sample) {
        validate(sample);
        var series=new MetricTypes.Series(sample.metric(),sample.dimensions());
        Instant received=receipts.databaseNow();
        MetricReceiptRepository.validateTimestamp(sample.collectedAt(),received);
        if (sample.availability()==MetricTypes.Availability.UNAVAILABLE) {
            receipts.recordUnavailable(request,sample);
            return new Candidate(sample,null,completed(sample,MetricTypes.AckStatus.UNAVAILABLE,sample.reason()));
        }
        var point=MetricPointIdentity.point(MetricPointIdentity.series(request.hostId(),request.agentId(),series),sample.collectedAt());
        return new Candidate(sample,new MetricReceiptRepository.Reserve(request,sample.sampleId(),series,point,
                MetricPointIdentity.contentHash(point,sample.value()),sample.sampleAgeMs(),MetricPointIdentity.storageHash(point,sample.value())),null);
    }

    /**
     * 只有整组事务成功提交后才使用预留结果；整组故障不覆盖既有立即拒绝。
     * @param request 可信连接上下文
     * @param candidates 本组最多二十个已校验候选
     * @return 与候选顺序完全相同的已提交预留或逐点回执
     */
    private List<Prepared> reserveCandidates(MetricTypes.Ingest request,List<Candidate> candidates) {
        var reservations=candidates.stream().filter(candidate->candidate.reservation()!=null).map(Candidate::reservation).toList();
        if (reservations.isEmpty()) return candidates.stream().map(Candidate::completed).toList();
        try {
            var outcomes=receipts.reserveBatch(reservations).iterator();
            List<Prepared> prepared=new ArrayList<>();
            for (var candidate:candidates) prepared.add(candidate.completed()!=null ? candidate.completed() : reserved(request,candidate.sample(),outcomes.next()));
            return List.copyOf(prepared);
        } catch (DataAccessException | TransactionException unavailable) {
            return candidates.stream().map(candidate->candidate.completed()!=null ? candidate.completed()
                    : completed(candidate.sample(),MetricTypes.AckStatus.RETRY,"METRIC_METADATA_UNAVAILABLE")).toList();
        }
    }

    /**
     * 映射已经提交的逐点预留，保存点失败与同批其他点的隔离。
     * @param request 可信身份上下文
     * @param sample 原始输入关联
     * @param outcome 对应候选的持久预留结果
     * @return 未决点或立即持久终态
     */
    private Prepared reserved(MetricTypes.Ingest request,MetricTypes.Sample sample,MetricReceiptRepository.ReservationResult outcome) {
        if (outcome.failure()!=null) return preparationFailure(request,sample,outcome.failure());
        var receipt=outcome.receipt();
        if (!receipt.status().equals("PENDING")) {
            receipts.recordAvailable(receipt);
            return new Prepared(sample,null,terminal(sample,receipt));
        }
        return new Prepared(sample,receipt,null);
    }

    /**
     * 业务拒绝保留审计，数据库失败保留重试责任，不吞掉其他编程异常。
     * @param request 可信身份上下文
     * @param sample 当前输入
     * @param failure 边界校验或数据库预留的明确失败
     * @return 逐点拒绝或暂缓
     */
    private Prepared preparationFailure(MetricTypes.Ingest request,MetricTypes.Sample sample,RuntimeException failure) {
        if (failure instanceof DataAccessException) return completed(sample,MetricTypes.AckStatus.RETRY,"METRIC_METADATA_UNAVAILABLE");
        if (failure instanceof ApiException rejected) {
            audit(request,sample,rejected.code());
            return completed(sample,rejected.status().value()==429 ? MetricTypes.AckStatus.RETRY : MetricTypes.AckStatus.REJECTED,rejected.code());
        }
        if (failure instanceof IllegalArgumentException) {
            audit(request,sample,"METRIC_INPUT_INVALID");
            return completed(sample,MetricTypes.AckStatus.REJECTED,"METRIC_INPUT_INVALID");
        }
        throw failure;
    }

    /**
     * 已预留前缀共用一次写入与有界原点读取，避免每个点独占两次 HTTP 往返。
     * @param request 当前机器身份上下文
     * @param pending 已完成 PG 预留且尚未终结的点
     * @return 原点裁决或整批暂不可核验的固定原因
     */
    private BatchCheck writeAndVerify(MetricTypes.Ingest request,List<Prepared> pending) {
        if (pending.isEmpty()) return new BatchCheck(Map.of(),null);
        try {
            identities.requireCurrent(request);
            Instant now=receipts.databaseNow();
            // 写前统一取数据库时刻；在途写入不能延长任何点的重传窗或确认期限。
            var writes=pending.stream().filter(point->now.isBefore(point.receipt().retryUntil()))
                    .map(point->new VmMetricsClient.WritePoint(point.receipt().point(),point.sample().value())).toList();
            if (!writes.isEmpty()) vm.write(writes);
            return new BatchCheck(origins.verify(pending.stream().map(Prepared::receipt).toList()),null);
        } catch (IOException unavailable) {
            return new BatchCheck(Map.of(),"VM_UNREADABLE");
        } catch (DataAccessException unavailable) {
            return new BatchCheck(Map.of(),"METRIC_METADATA_UNAVAILABLE");
        }
    }

    /**
     * 精确读回后提交 CAS，期限恰界和并发状态改变均重新读取持久裁决。
     * @param prepared 保留原输入顺序及采样关联的预留结果
     * @param checked 有界批量原点裁决
     * @param confirmations 匹配点已提交的持久裁决
     * @return 成功、暂缓或永久拒绝
     */
    private MetricTypes.PointAck resolve(Prepared prepared,BatchCheck checked,Confirmations confirmations) {
        if (prepared.acknowledgement()!=null) return prepared.acknowledgement();
        String key=prepared.receipt().point().key();
        if (checked.outcomes().get(key)==MetricOriginVerifier.Outcome.MATCH) {
            if (confirmations.unavailable().contains(key)) return ack(prepared.sample(),MetricTypes.AckStatus.RETRY,"METRIC_METADATA_UNAVAILABLE");
            return currentAck(prepared.sample(),confirmations.receipts().get(key));
        }
        try { return commit(prepared,checked); }
        catch (DataAccessException unavailable) { return ack(prepared.sample(),MetricTypes.AckStatus.RETRY,"METRIC_METADATA_UNAVAILABLE"); }
    }

    /**
     * 每个点仍独立提交期限 CAS，批量读取成功本身不代表已经持久确认。
     * @param prepared 单点采样及其首次预留快照
     * @param checked 同批原点核验结果
     * @return 当前单点已提交状态
     */
    private MetricTypes.PointAck commit(Prepared prepared,BatchCheck checked) {
        var receipt=prepared.receipt();
        if (checked.failure()!=null) {
            receipts.schedule(receipt,checked.failure().equals("VM_UNREADABLE") ? "VM_UNREADABLE" : "METADATA_UNAVAILABLE","UNKNOWN");
            return ack(prepared.sample(),MetricTypes.AckStatus.RETRY,checked.failure());
        }
        var outcome=checked.outcomes().get(receipt.point().key());
        if (outcome==MetricOriginVerifier.Outcome.CONFLICT) receipts.rejectConflict(receipt);
        else if (outcome==MetricOriginVerifier.Outcome.UNVERIFIABLE_LEGACY) receipts.schedule(receipt,"VM_LEGACY_HASH_REQUIRES_REPLAY","UNKNOWN");
        else receipts.schedule(receipt,"VM_ABSENT_AT_CHECK","ABSENT_AT_CHECK");
        var current=receipts.find(receipt.point().key()).getFirst();
        return currentAck(prepared.sample(),current);
    }

    /**
     * 当前数据库快照仍为未决时继续重试，只有持久确认终态才能成功。
     * @param sample 原采样关联
     * @param receipt 已提交的当前接收状态
     * @return 与持久状态一致的单点回执
     */
    private static MetricTypes.PointAck currentAck(MetricTypes.Sample sample,MetricReceiptRepository.Receipt receipt) {
        return receipt.status().equals("PENDING") ? ack(sample,MetricTypes.AckStatus.RETRY,receipt.reason()) : terminal(sample,receipt);
    }

    /**
     * 未决预留及立即可返回的回执互斥，避免把部分失败误算成批次成功。
     * @param sample 原始采样关联
     * @param receipt 未决预留，立即终态时为空
     * @param acknowledgement 立即回执，未决预留时为空
     */
    private record Prepared(MetricTypes.Sample sample,MetricReceiptRepository.Receipt receipt,MetricTypes.PointAck acknowledgement) {}

    /**
     * 边界校验与持久预留之间的临时候选，不能作为存储成功依据。
     * @param sample 原始采样关联
     * @param reservation 合法预留请求，立即回执时为空
     * @param completed 立即回执，等待预留时为空
     */
    private record Candidate(MetricTypes.Sample sample,MetricReceiptRepository.Reserve reservation,Prepared completed) {}

    /**
     * 有界原点核验结果，失败时不携带可被误用的部分成功裁决。
     * @param outcomes 按逻辑点键索引的原点裁决
     * @param failure 暂不可核验的固定原因，成功时为空
     */
    private record BatchCheck(Map<String,MetricOriginVerifier.Outcome> outcomes,String failure) {}

    /**
     * 确认事务完成后的快照及暂不可用集合，不保留任何指标数值。
     * @param receipts 当前持久接收状态
     * @param unavailable 确认事务失败、必须重试的点键
     */
    private record Confirmations(Map<String,MetricReceiptRepository.Receipt> receipts,Set<String> unavailable) {}

    /**
     * 创建无需 VM 调用的单点回执，保持输入的原始关联。
     * @param sample 原始采样
     * @param status 明确单点状态
     * @param reason 固定原因
     * @return 已完成预处理的单点
     */
    private static Prepared completed(MetricTypes.Sample sample,MetricTypes.AckStatus status,String reason) {
        return new Prepared(sample,null,ack(sample,status,reason));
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
