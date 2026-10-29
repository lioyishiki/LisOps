package io.lisops.controlplane.metrics.service.impl;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.lisops.controlplane.metrics.service.MetricDiscardService;
import io.lisops.controlplane.metrics.validation.MetricPointIdentity;
import io.lisops.foundation.http.ApiException;
import io.lisops.foundation.metrics.MetricTypes;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/** 接收无值丢弃事实，只作身份关联和损失可见性，绝不修改指标状态或代替成功回执。 */
@Service("metricDiscardService")
public class MetricDiscardServiceImpl implements MetricDiscardService {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final MetricIdentityGuard identities;
    private final ObjectMapper json;

    /**
     * 注入有界摘要存储及可信连接校验。
     * @param jdbc 权威数据库入口
     * @param transactions 短事务执行器
     * @param identities 当前连接验证
     * @param json 规范摘要编码
     */
    public MetricDiscardServiceImpl(JdbcTemplate jdbc,TransactionTemplate transactions,MetricIdentityGuard identities,ObjectMapper json) {
        this.jdbc=jdbc; this.transactions=transactions; this.identities=identities; this.json=json;
    }

    /**
     * 去重及代际校验通过后仅确认摘要已经持久接收。
     * @param request 当前机器连接与摘要
     * @return 摘要回执，不能用于 STORED 计数
     */
    public MetricTypes.DiscardAck receive(MetricTypes.DiscardIngest request) {
        MetricTypes.Ingest context=new MetricTypes.Ingest(request.hostId(),request.agentId(),request.connectionEpoch(),request.gatewayId(),request.connectionId(),
                request.credentialVersion(),request.recoveryGeneration(),List.of());
        identities.requireCurrent(context); validate(request.summary());
        String digest=digest(request.summary());
        MetricTypes.DiscardAck acknowledgement=transactions.execute(status->{
            jdbc.execute("SET LOCAL lock_timeout='100ms'");
            jdbc.query("SELECT id FROM agents WHERE id=? FOR UPDATE",(row,index)->row.getObject(1,UUID.class),request.agentId());
            return commit(request,digest);
        });
        identities.requireCurrent(context);
        return acknowledgement;
    }

    /**
     * 严格绑定代际、序号、时间和精确关联；粗粒度 count 不能替代点清单。
     * @param request 当前主机绑定上下文
     * @param hash 完整无值摘要的内容摘要
     * @return 只代表摘要接收的结果
     */
    private MetricTypes.DiscardAck commit(MetricTypes.DiscardIngest request,String hash) {
        var summary=request.summary();
        var prior=jdbc.query("SELECT summary_hash FROM metric_discard_summaries WHERE agent_id=? AND spool_generation=? AND loss_seq=?",
                (row,index)->row.getString(1),request.agentId(),summary.spoolGeneration(),summary.lossSeq());
        if (!prior.isEmpty()) { if (!prior.getFirst().equals(hash)) throw rejected("SUMMARY_CONTENT_CONFLICT"); return acknowledgement(summary); }
        checkTimestamp(summary); checkGeneration(request.agentId(),summary);
        for (var point:summary.points()) checkPoint(request.agentId(),point);
        Long count=jdbc.queryForObject("SELECT count(*) FROM metric_discard_summaries WHERE agent_id=? AND expires_at>clock_timestamp()",Long.class,request.agentId());
        if (count!=null && count>=8192) throw new ApiException("SUMMARY_BACKPRESSURE","丢弃摘要达到容量限制",HttpStatus.TOO_MANY_REQUESTS);
        jdbc.update("""
                INSERT INTO metric_discard_summaries(agent_id,spool_generation,loss_seq,summary_hash,point_count,reason,incomplete,missing_summary_count)
                VALUES (?,?,?,?,?,?,?,?)
                """,request.agentId(),summary.spoolGeneration(),summary.lossSeq(),hash,summary.count(),summary.reason(),summary.summaryIncomplete(),summary.missingSummaryCount());
        for (var point:summary.points()) jdbc.update("INSERT INTO metric_discard_points(agent_id,spool_generation,loss_seq,sample_id,point_key_hash) VALUES (?,?,?,?,?)",
                request.agentId(),summary.spoolGeneration(),summary.lossSeq(),point.sampleId(),point.pointKeyHash());
        return acknowledgement(summary);
    }

    /**
     * 同代际只允许单调序号，新建缓冲须从一开始且不能回到已退役代际。
     * @param agentId 当前可信探针
     * @param summary 当前无值摘要
     */
    private void checkGeneration(UUID agentId,MetricTypes.LossSummary summary) {
        var current=jdbc.query("SELECT spool_generation,last_loss_seq FROM metric_loss_generations WHERE agent_id=? FOR UPDATE",
                (row,index)->new Generation(row.getObject(1,UUID.class),row.getLong(2)),agentId);
        if (!current.isEmpty()) {
            Generation previous=current.getFirst();
            if (previous.id().equals(summary.spoolGeneration())) {
                if (summary.lossSeq()<=previous.sequence()) throw rejected("SUMMARY_SEQUENCE_REPLAY");
            } else {
                Integer retired=jdbc.queryForObject("SELECT count(*) FROM metric_loss_generation_history WHERE agent_id=? AND spool_generation=?",Integer.class,agentId,summary.spoolGeneration());
                if (summary.lossSeq()!=1 || (retired!=null && retired>0)) throw rejected("SUMMARY_GENERATION_REPLAY");
                Long generations=jdbc.queryForObject("SELECT count(*) FROM metric_loss_generation_history WHERE agent_id=?",Long.class,agentId);
                if (generations!=null && generations>=64) throw new ApiException("SUMMARY_GENERATION_BACKPRESSURE","缓冲代际更换达到保留期容量限制",HttpStatus.TOO_MANY_REQUESTS);
                jdbc.update("INSERT INTO metric_loss_generation_history(agent_id,spool_generation) VALUES (?,?) ON CONFLICT DO NOTHING",agentId,previous.id());
            }
        }
        jdbc.update("INSERT INTO metric_loss_generations(agent_id,spool_generation,last_loss_seq) VALUES (?,?,?) ON CONFLICT(agent_id) DO UPDATE SET spool_generation=excluded.spool_generation,last_loss_seq=excluded.last_loss_seq",
                agentId,summary.spoolGeneration(),summary.lossSeq());
    }

    /**
     * 使用当前探针的 sampleId 和完整点摘要核对，已知其他探针点不可冒认。
     * @param agentId 当前可信探针
     * @param point 无值丢弃关联
     */
    private void checkPoint(UUID agentId,MetricTypes.LostPoint point) {
        var keys=jdbc.query("SELECT point_key FROM metric_sample_associations WHERE agent_id=? AND sample_id=?",(row,index)->row.getString(1),agentId,point.sampleId());
        if (!keys.isEmpty() && !point.pointKeyHash().equals(keys.getFirst())) throw rejected("SUMMARY_POINT_MISMATCH");
        var owners=jdbc.query("SELECT agent_id FROM metric_point_keys WHERE point_key=?",(row,index)->row.getObject(1,UUID.class),point.pointKeyHash());
        if (!owners.isEmpty() && !owners.getFirst().equals(agentId)) throw rejected("SUMMARY_POINT_MISMATCH");
        // 从未预留的本地丢弃点允许缺少 PG 对应项；此事实不授予创建、确认或终结点的权限。
    }

    /**
     * 摘要最长二十四小时，时间范围必须有序且不能远超数据库当前时钟。
     * @param summary 外部摘要
     */
    private void checkTimestamp(MetricTypes.LossSummary summary) {
        Instant now=jdbc.queryForObject("SELECT clock_timestamp()",java.sql.Timestamp.class).toInstant();
        if (summary.from()<now.minusSeconds(86400).toEpochMilli() || summary.to()>now.plusSeconds(120).toEpochMilli()) throw rejected("SUMMARY_TIMESTAMP_INVALID");
    }

    /**
     * 校验清单数量和固定原因，摘要缺失不得伪装零损失。
     * @param summary 外部摘要
     */
    private static void validate(MetricTypes.LossSummary summary) {
        if (summary==null || summary.spoolGeneration()==null || summary.lossSeq()<1 || summary.lossSeq()>9007199254740991L
                || summary.points()==null || summary.points().size()>200 || summary.count()!=summary.points().size()
                || summary.from()<=0 || summary.to()<summary.from() || summary.missingSummaryCount()<0 || summary.missingSummaryCount()>9007199254740991L
                || summary.reason()==null || !Set.of("TTL_EXPIRED","CAPACITY_EXCEEDED","SUMMARY_INCOMPLETE").contains(summary.reason())) throw rejected("SUMMARY_INVALID");
        Set<UUID> unique=new HashSet<>();
        for (var point:summary.points()) if (point==null || point.sampleId()==null || !unique.add(point.sampleId())
                || point.pointKeyHash()==null || !point.pointKeyHash().matches("[0-9a-f]{64}")) throw rejected("SUMMARY_POINT_INVALID");
        if (summary.count()==0 && !summary.summaryIncomplete() && summary.missingSummaryCount()==0) throw rejected("SUMMARY_EMPTY");
        if (summary.reason().equals("SUMMARY_INCOMPLETE") && (summary.count()!=0 || !summary.summaryIncomplete() || summary.missingSummaryCount()==0)) throw rejected("SUMMARY_INCOMPLETE_INVALID");
    }

    /**
     * 规范编码无值摘要以检测同代际序号的内容改变。
     * @param summary 已校验摘要
     * @return SHA-256 内容摘要
     */
    private String digest(MetricTypes.LossSummary summary) {
        try { return MetricPointIdentity.digest(json.writeValueAsString(summary)); }
        catch (JsonProcessingException invalid) { throw new IllegalStateException("SUMMARY_ENCODING_FAILED",invalid); }
    }

    /**
     * 摘要不完整时明确保留损失未知语义。
     * @param summary 已提交摘要
     * @return 固定摘要回执
     */
    private static MetricTypes.DiscardAck acknowledgement(MetricTypes.LossSummary summary) {
        return new MetricTypes.DiscardAck(true,summary.summaryIncomplete() || summary.missingSummaryCount()>0 ? "UNKNOWN_LOSS" : "COMPLETE");
    }

    /**
     * 生成不包含摘要正文的拒绝。
     * @param reason 固定原因
     * @return 输入冲突
     */
    private static ApiException rejected(String reason) { return new ApiException(reason,"丢弃摘要的绑定、时限或序号不符合要求",HttpStatus.CONFLICT); }

    /**
     * 当前缓冲代际快照。
     * @param id 持久 UUID
     * @param sequence 最后提交的单调序号
     */
    private record Generation(UUID id,long sequence) {}
}
