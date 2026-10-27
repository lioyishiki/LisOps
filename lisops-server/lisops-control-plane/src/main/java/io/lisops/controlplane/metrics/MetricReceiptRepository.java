package io.lisops.controlplane.metrics;

import io.lisops.foundation.http.ApiException;
import io.lisops.foundation.metrics.MetricTypes;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.support.TransactionTemplate;

/** 仅持久化点身份、内容摘要和接收状态，以数据库当前时刻执行不可逆期限裁决。 */
@Repository
public class MetricReceiptRepository {
    private static final String PROJECTION="SELECT k.*,r.*,clock_timestamp() AS db_now FROM metric_point_keys k JOIN metric_receipts r USING(point_key,first_received_at) ";
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final MetricDimensionRegistry registry;
    private final MetricIdentityGuard identities;

    /**
     * 注入接收事务和授权边界，VM 调用不属于该事务。
     * @param jdbc 权威数据库入口
     * @param transactions 短事务执行器
     * @param registry 有界系列与维度账
     * @param identities 当前身份校验
     */
    public MetricReceiptRepository(JdbcTemplate jdbc,TransactionTemplate transactions,MetricDimensionRegistry registry,MetricIdentityGuard identities) {
        this.jdbc=jdbc; this.transactions=transactions; this.registry=registry; this.identities=identities;
    }

    /**
     * 无数值接收投影，数据库时间用于重传窗口决策。
     * @param point 精确规范点键
     * @param contentHash 不可变内容摘要
     * @param hostId 可信主机
     * @param agentId 可信探针
     * @param recoveryGeneration 首次预留绑定的恢复代际
     * @param credentialVersion 首次预留绑定的凭据版本
     * @param firstReceivedAt 不可变首次接收时间
     * @param sampleAgeMs 首次收到的单调采样年龄
     * @param quality 不可变首次质量
     * @param status PENDING、CONFIRMED 或 REJECTED
     * @param reason 固定原因
     * @param storageOutcome 对存储结果的有界结论
     * @param retryUntil 十分钟停止重写
     * @param hardDeadline 十五分钟硬终结
     * @param protectUntil 七天十分钟保护边界
     * @param firstConfirmedAt 首次确认提交时刻
     * @param terminalAt 不可逆终态时刻
     * @param version 乐观并发版本
     * @param attempts 只读对账尝试数
     * @param dbNow 本次数据库查询的权威当前时刻
     */
    public record Receipt(MetricPointIdentity.PointKey point,String contentHash,UUID hostId,UUID agentId,String recoveryGeneration,
                          long credentialVersion,Instant firstReceivedAt,long sampleAgeMs,Set<String> quality,String status,String reason,
                          String storageOutcome,Instant retryUntil,Instant hardDeadline,Instant protectUntil,Instant firstConfirmedAt,
                          Instant terminalAt,long version,int attempts,Instant dbNow) {}

    /**
     * 首次预留所需的不可变身份与摘要，数值只停留调用栈，不进入该请求。
     * @param request 当前机器身份上下文
     * @param sampleId 原采样关联
     * @param series 规范系列请求
     * @param point 精确点键
     * @param hash 内容摘要
     * @param ageMs 当前首次采样年龄
     */
    public record Reserve(MetricTypes.Ingest request,UUID sampleId,MetricTypes.Series series,MetricPointIdentity.PointKey point,
                          String hash,long ageMs) {}

    /**
     * 在同一事务中预留身份和关联，重传不会延长任何期限。
     * @param reservation 仅含摘要的预留输入
     * @return 当前持久接收状态
     * @throws ApiException 同点异值、关联复用或背压水位超限
     */
    public Receipt reserve(Reserve reservation) {
        return transactions.execute(status->{
            registry.lockBudget();
            registry.requireRegistered(reservation.request().hostId(),reservation.request().agentId(),reservation.series());
            List<Receipt> existing=find(reservation.point().key());
            if (existing.isEmpty()) create(reservation);
            Receipt receipt=find(reservation.point().key()).getFirst();
            if (!receipt.point().equals(reservation.point()) || !receipt.contentHash().equals(reservation.hash())) throw conflict();
            associate(receipt,reservation.sampleId());
            expire(receipt.point().key());
            return find(receipt.point().key()).getFirst();
        });
    }

    /**
     * 创建新身份前再次校验时间及容量，数据库时钟不受客户端采样时钟影响。
     * @param reservation 新点不可变元数据
     */
    private void create(Reserve reservation) {
        Instant received=databaseNow();
        validateTimestamp(reservation.point().collectedAt(),received);
        if (registry.budget(reservation.request().hostId(),reservation.request().agentId()).newIdentityPaused()) {
            throw new ApiException("METRIC_BACKPRESSURE","指标接收积压达到限制，请保留有界缓冲后重试",HttpStatus.TOO_MANY_REQUESTS);
        }
        MetricPointIdentity.SeriesKey series=registry.reserveSeries(reservation.request().hostId(),reservation.request().agentId(),reservation.series());
        ensurePartition(received);
        jdbc.update("""
                INSERT INTO metric_point_keys(point_key,series_key,canonical_labels,collected_at,content_hash,host_id,agent_id,
                  recovery_generation,credential_version,first_received_at) VALUES (?,?,?,?,?,?,?,?,?,?)
                """,reservation.point().key(),series.key(),series.labels(),reservation.point().collectedAt(),reservation.hash(),
                reservation.request().hostId(),reservation.request().agentId(),reservation.request().recoveryGeneration(),
                reservation.request().credentialVersion(),Timestamp.from(received));
        jdbc.update("""
                INSERT INTO metric_receipts(point_key,first_received_at,first_sample_age_ms,quality,retry_until,hard_deadline,protect_until,next_check_at)
                VALUES (?,?,?,string_to_array(?,','),?::timestamptz+interval '10 minutes',?::timestamptz+interval '15 minutes',?::timestamptz+interval '7 days 10 minutes',?)
                """,reservation.point().key(),Timestamp.from(received),reservation.ageMs(),String.join(",",MetricIngestionService.quality(reservation.point().collectedAt(),reservation.ageMs(),received)),
                Timestamp.from(received),Timestamp.from(received),Timestamp.from(received),Timestamp.from(received));
    }

    /**
     * 关联 sampleId 并限制同一点恶意更换关联的资源放大，不改变逻辑身份。
     * @param receipt 当前接收元数据
     * @param sampleId 跨重试稳定的关联
     */
    private void associate(Receipt receipt,UUID sampleId) {
        List<String> prior=jdbc.query("SELECT point_key FROM metric_sample_associations WHERE agent_id=? AND sample_id=?",
                (row,index)->row.getString(1),receipt.agentId(),sampleId);
        if (!prior.isEmpty()) { if (!prior.getFirst().equals(receipt.point().key())) throw conflict(); return; }
        Long associations=jdbc.queryForObject("SELECT count(*) FROM metric_sample_associations WHERE point_key=?",Long.class,receipt.point().key());
        if (associations!=null && associations>=64) throw new ApiException("METRIC_ASSOCIATION_BUDGET","指标关联数量超过限制",HttpStatus.TOO_MANY_REQUESTS);
        jdbc.update("INSERT INTO metric_sample_associations(agent_id,sample_id,point_key) VALUES (?,?,?)",receipt.agentId(),sampleId,receipt.point().key());
    }

    /**
     * VM 精确读回一致后，以数据库执行时刻和行版本提交确认。
     * @param receipt 发起 VM 检查时的版本快照
     * @return 本次 CAS 确认成功时为 true；到期、失效或并发输掉时为 false
     */
    public boolean confirm(Receipt receipt) {
        return Boolean.TRUE.equals(transactions.execute(status->{
            jdbc.execute("SET LOCAL lock_timeout='100ms'");
            expire(receipt.point().key());
            if (!identities.lockActive(receipt)) return false;
            boolean confirmed=jdbc.update("""
                    UPDATE metric_receipts SET status='CONFIRMED',reason='VM_EXACT_POINT_CONFIRMED',storage_outcome='MATCH',
                      first_confirmed_at=clock_timestamp(),terminal_at=clock_timestamp(),row_version=row_version+1
                    WHERE point_key=? AND first_received_at=? AND status='PENDING' AND row_version=? AND clock_timestamp()<hard_deadline
                    """,receipt.point().key(),Timestamp.from(receipt.firstReceivedAt()),receipt.version())==1;
            if (confirmed) recordAvailable(find(receipt.point().key()).getFirst());
            return confirmed;
        }));
    }

    /**
     * 到期 CAS 无需 payload 和摘要，可独立于 VM 健康执行。
     * @param pointKey 原始点键
     * @return 成功转换的行数
     */
    public int expire(String pointKey) {
        return jdbc.update("""
                UPDATE metric_receipts SET status='REJECTED',reason='UNCONFIRMED_EXPIRED',terminal_at=clock_timestamp(),row_version=row_version+1
                WHERE point_key=? AND status='PENDING' AND clock_timestamp()>=hard_deadline
                """,pointKey);
    }

    /**
     * 保留异值冲突的原 hash，不覆盖 VM 或既有终态。
     * @param receipt 检查时的元数据
     * @return 本次冲突 CAS 是否获胜
     */
    public boolean rejectConflict(Receipt receipt) {
        expire(receipt.point().key());
        return jdbc.update("""
                UPDATE metric_receipts SET status='REJECTED',reason='STORAGE_CONFLICT',storage_outcome='CONFLICT',
                  terminal_at=clock_timestamp(),last_checked_at=clock_timestamp(),row_version=row_version+1
                WHERE point_key=? AND first_received_at=? AND status='PENDING' AND row_version=? AND clock_timestamp()<hard_deadline
                """,receipt.point().key(),Timestamp.from(receipt.firstReceivedAt()),receipt.version())==1;
    }

    /**
     * 保存缺失/不可读结果并有界退避；超过十分钟后只读，不延长硬期限。
     * @param receipt 原版本
     * @param reason 固定检查原因
     * @param outcome UNKNOWN 或 ABSENT_AT_CHECK
     */
    public void schedule(Receipt receipt,String reason,String outcome) {
        int[] delays={1,2,4,8,16,30};
        int delay=delays[Math.min(receipt.attempts(),delays.length-1)];
        jdbc.update("""
                UPDATE metric_receipts SET reason=?,storage_outcome=?,reconciliation_attempts=reconciliation_attempts+1,
                  last_checked_at=clock_timestamp(),next_check_at=least(hard_deadline,clock_timestamp()+?*interval '1 second'),row_version=row_version+1
                WHERE point_key=? AND first_received_at=? AND status='PENDING' AND row_version=? AND clock_timestamp()<hard_deadline
                """,reason,outcome,delay,receipt.point().key(),Timestamp.from(receipt.firstReceivedAt()),receipt.version());
        expire(receipt.point().key());
    }

    /**
     * 根据精确键读取接收元数据。
     * @param pointKey 固定点键
     * @return 零或一条元数据
     */
    public List<Receipt> find(String pointKey) { return jdbc.query(PROJECTION+"WHERE k.point_key=?",this::receiptRow,pointKey); }

    /**
     * 查询一个固定系列的接收元数据，窗口严格半开且没有数值投影。
     * @param seriesKey 规范系列键
     * @param from 包含的毫秒起点
     * @param to 不包含的毫秒终点
     * @return 有界元数据，超限由调用方明确拒绝
     */
    public List<Receipt> window(String seriesKey,long from,long to) {
        return jdbc.query(PROJECTION+"WHERE k.series_key=? AND k.collected_at>=? AND k.collected_at<? ORDER BY k.collected_at LIMIT 100001",
                this::receiptRow,seriesKey,from,to);
    }

    /**
     * 领取有界只读对账任务，跨 VM 调用不保留事务和行锁。
     * @param limit 本批上限，不超过二百
     * @return 已增加版本并占用五秒检查租约的元数据
     */
    public List<Receipt> claimDue(int limit) {
        return transactions.execute(status->{
            List<String> keys=jdbc.query("""
                    SELECT point_key FROM metric_receipts WHERE status='PENDING' AND next_check_at<=clock_timestamp()
                      AND hard_deadline>clock_timestamp() ORDER BY next_check_at,point_key LIMIT ? FOR UPDATE SKIP LOCKED
                    """,(row,index)->row.getString(1),Math.min(limit,200));
            for (String key:keys) jdbc.update("UPDATE metric_receipts SET next_check_at=clock_timestamp()+interval '5 seconds',row_version=row_version+1 WHERE point_key=? AND status='PENDING'",key);
            return keys.stream().flatMap(key->find(key).stream()).toList();
        });
    }

    /**
     * 分批硬终结，和确认 CAS 只有一个能够获胜。
     * @return 本批持久终结数量
     */
    public int expireBatch() {
        return jdbc.update("""
                WITH due AS (SELECT point_key,first_received_at FROM metric_receipts WHERE status='PENDING'
                  AND hard_deadline<=clock_timestamp() ORDER BY hard_deadline,point_key LIMIT 1000 FOR UPDATE SKIP LOCKED)
                UPDATE metric_receipts r SET status='REJECTED',reason='UNCONFIRMED_EXPIRED',terminal_at=clock_timestamp(),row_version=row_version+1
                FROM due WHERE r.point_key=due.point_key AND r.first_received_at=due.first_received_at AND r.status='PENDING' AND clock_timestamp()>=r.hard_deadline
                """);
    }

    /**
     * 清理只作用于保护期结束的终态，先同事务持久无值聚合审计。
     * @return 本批物理清理身份数
     */
    public int cleanupBatch() {
        return transactions.execute(status->{
            jdbc.execute("SET LOCAL lock_timeout='100ms'");
            List<Receipt> receipts=jdbc.query(PROJECTION+"WHERE r.status<>'PENDING' AND clock_timestamp()>=greatest(r.protect_until,r.terminal_at) ORDER BY r.protect_until,k.point_key LIMIT 1000 FOR UPDATE OF k,r SKIP LOCKED",this::receiptRow);
            for (Receipt receipt:receipts) {
                audit(receipt);
                jdbc.update("DELETE FROM metric_point_keys WHERE point_key=?",receipt.point().key());
            }
            return receipts.size();
        });
    }

    /**
     * 清理有限 TTL 的辅助审计和无点引用的过期系列，不删除有效身份。
     * @return 本轮辅助清理的总行数
     */
    public int cleanupAuxiliary() {
        return transactions.execute(status->{
            jdbc.execute("SET LOCAL lock_timeout='100ms'");
            // 五类父记录各至多二百；子关联由外键级联，避免一次追赶清理无限占用事务。
            int cleared=jdbc.update("DELETE FROM metric_discard_summaries WHERE (agent_id,spool_generation,loss_seq) IN (SELECT agent_id,spool_generation,loss_seq FROM metric_discard_summaries WHERE expires_at<=clock_timestamp() ORDER BY expires_at,agent_id,loss_seq LIMIT 200)");
            cleared+=jdbc.update("DELETE FROM metric_terminal_audits WHERE (agent_id,audit_minute,reason,status,storage_outcome) IN (SELECT agent_id,audit_minute,reason,status,storage_outcome FROM metric_terminal_audits WHERE expires_at<=clock_timestamp() ORDER BY expires_at,agent_id,audit_minute LIMIT 200)");
            cleared+=jdbc.update("DELETE FROM metric_input_audits WHERE (agent_id,audit_minute) IN (SELECT agent_id,audit_minute FROM metric_input_audits WHERE expires_at<=clock_timestamp() ORDER BY expires_at,agent_id,audit_minute LIMIT 200)");
            cleared+=jdbc.update("DELETE FROM metric_loss_generation_history WHERE (agent_id,spool_generation) IN (SELECT agent_id,spool_generation FROM metric_loss_generation_history WHERE retired_at<clock_timestamp()-interval '7 days' ORDER BY retired_at,agent_id LIMIT 200)");
            cleared+=jdbc.update("DELETE FROM metric_series_registry WHERE series_key IN (SELECT s.series_key FROM metric_series_registry s WHERE retain_until<=clock_timestamp() AND NOT EXISTS (SELECT 1 FROM metric_point_keys k WHERE k.series_key=s.series_key) ORDER BY retain_until,series_key LIMIT 200)");
            dropEmptyPartitions();
            return cleared;
        });
    }

    /** 空的八天以前分区才允许删除，任何未决或仍保护的实际行都会阻止分区删除。 */
    private void dropEmptyPartitions() {
        List<String> partitions=jdbc.query("""
                SELECT child.relname FROM pg_inherits inheritance JOIN pg_class parent ON parent.oid=inheritance.inhparent
                JOIN pg_class child ON child.oid=inheritance.inhrelid JOIN pg_namespace namespace ON namespace.oid=child.relnamespace
                WHERE parent.oid='metric_receipts'::regclass AND namespace.nspname=current_schema() ORDER BY child.relname LIMIT 2
                """,(row,index)->row.getString(1));
        String cutoff="metric_receipts_"+databaseNow().atZone(ZoneOffset.UTC).toLocalDate().minusDays(8).format(DateTimeFormatter.BASIC_ISO_DATE);
        for (String partition:partitions) {
            if (!partition.matches("metric_receipts_[0-9]{8}") || partition.compareTo(cutoff)>0) continue;
            if (Boolean.TRUE.equals(jdbc.queryForObject("SELECT NOT EXISTS (SELECT 1 FROM "+partition+" LIMIT 1)",Boolean.class))) jdbc.execute("DROP TABLE "+partition);
        }
    }

    /**
     * 获取真实数据库当前时间，禁止用事务开始时间进行期限确认。
     * @return clock_timestamp 的当前时刻
     */
    public Instant databaseNow() { return jdbc.queryForObject("SELECT clock_timestamp()",Timestamp.class).toInstant(); }

    /**
     * 单独记录平台不支持/权限/采样失败的最新无值观测，不创建数值接收成功身份。
     * @param request 当前可信连接
     * @param sample 明确不可用的观测
     */
    public void recordUnavailable(MetricTypes.Ingest request,MetricTypes.Sample sample) {
        transactions.executeWithoutResult(status->{
            registry.lockBudget();
            registry.requireRegistered(request.hostId(),request.agentId(),new MetricTypes.Series(sample.metric(),sample.dimensions()));
            Instant received=databaseNow();
            var canonical=registry.reserveSeries(request.hostId(),request.agentId(),new MetricTypes.Series(sample.metric(),sample.dimensions()));
            Set<String> quality=MetricIngestionService.quality(sample.collectedAt(),sample.sampleAgeMs(),received);
            if (quality.contains("CLOCK_AHEAD") || quality.contains("CLOCK_SKEW") || quality.contains("BACKFILL")) return;
            saveAvailability(new Availability(canonical.key(),sample.collectedAt(),received,"UNAVAILABLE",sample.reason(),quality));
        });
    }

    /**
     * 已确认新实时点清除旧的不可用提示，迟到补传不会回滚最新可用性。
     * @param receipt 已确认接收元数据
     */
    public void recordAvailable(Receipt receipt) {
        if (!receipt.status().equals("CONFIRMED") || !receipt.quality().equals(Set.of("GOOD"))
                || receipt.sampleAgeMs()+java.time.Duration.between(receipt.firstReceivedAt(),receipt.firstConfirmedAt()).toMillis()>30000) return;
        saveAvailability(new Availability(receipt.point().seriesKey(),receipt.point().collectedAt(),receipt.firstReceivedAt(),"AVAILABLE",null,receipt.quality()));
    }

    /**
     * 返回请求窗内最近不可用原因，过期状态不继续伪装当前能力。
     * @param seriesKey 固定系列键
     * @param from 包含起点
     * @param to 不包含终点
     * @return 零或一个固定不可用原因
     */
    public Set<String> unavailableReasons(String seriesKey,long from,long to) {
        return Set.copyOf(jdbc.query("SELECT reason FROM metric_availability WHERE series_key=? AND availability='UNAVAILABLE' AND collected_at>=? AND collected_at<? AND expires_at>clock_timestamp()",
                (row,index)->row.getString(1),seriesKey,from,to));
    }

    /**
     * 单调更新无值可用性；同采样毫秒的真实确认可以取代先前不可用提示。
     * @param observation 无值最新状态
     */
    private void saveAvailability(Availability observation) {
        jdbc.update("""
                INSERT INTO metric_availability(series_key,collected_at,received_at,availability,reason,quality,expires_at)
                VALUES (?,?,?,?,?,string_to_array(?,','),?::timestamptz+interval '7 days 10 minutes')
                ON CONFLICT(series_key) DO UPDATE SET collected_at=excluded.collected_at,received_at=excluded.received_at,
                  availability=excluded.availability,reason=excluded.reason,quality=excluded.quality,expires_at=excluded.expires_at
                WHERE excluded.collected_at>metric_availability.collected_at
                  OR (excluded.collected_at=metric_availability.collected_at AND excluded.availability='AVAILABLE' AND metric_availability.availability='UNAVAILABLE')
                """,observation.seriesKey(),observation.collectedAt(),Timestamp.from(observation.receivedAt()),observation.status(),observation.reason(),String.join(",",observation.quality()),Timestamp.from(observation.receivedAt()));
    }

    /**
     * 无值可用性写入对象。
     * @param seriesKey 固定系列键
     * @param collectedAt 实际观测时间
     * @param receivedAt 数据库首次观测接收时间
     * @param status AVAILABLE 或 UNAVAILABLE
     * @param reason 不可用固定原因
     * @param quality 固定质量
     */
    private record Availability(String seriesKey,long collectedAt,Instant receivedAt,String status,String reason,Set<String> quality) {}

    /**
     * 聚合拒绝观测审计，每探针每分钟至多一行，明确不计作成功/终态逻辑身份数。
     * @param agentId 当前可信探针
     * @param sampleId 可空采样关联
     * @param reason 固定拒绝原因
     */
    public void auditInput(UUID agentId,UUID sampleId,String reason) {
        String identity=MetricPointIdentity.digest(agentId+"\n"+sampleId+"\n"+reason);
        jdbc.update("""
                INSERT INTO metric_input_audits(agent_id,audit_minute,observation_count,reason,identity_digest)
                VALUES (?,date_trunc('minute',clock_timestamp()),1,?,?) ON CONFLICT(agent_id,audit_minute) DO UPDATE
                SET observation_count=metric_input_audits.observation_count+1,
                  reason=CASE WHEN metric_input_audits.reason=excluded.reason THEN excluded.reason ELSE 'MULTIPLE_REASONS' END,
                  identity_digest=encode(sha256(convert_to(metric_input_audits.identity_digest||excluded.identity_digest,'UTF8')),'hex')
                """,agentId,reason,identity);
    }

    /**
     * 初次预留和墓碑清除后的重放均使用相同 raw7d 边界。
     * @param collectedAt 客户端采样毫秒
     * @param now 数据库当前时刻
     * @throws ApiException 到期或超前超过一百二十秒
     */
    public static void validateTimestamp(long collectedAt,Instant now) {
        long nowMs=now.toEpochMilli();
        if (collectedAt<nowMs-604800000L) throw new ApiException("RAW_RETENTION_EXPIRED","指标采样已超出七天保留窗口",HttpStatus.BAD_REQUEST);
        if (collectedAt>nowMs+120000L) throw new ApiException("FUTURE_TIMESTAMP","指标采样时间超出允许范围",HttpStatus.BAD_REQUEST);
    }

    /**
     * 每日分区名只来自数据库 UTC 日期，不接受用户传入 SQL 标识符。
     * @param received 数据库首次接收时间
     */
    private void ensurePartition(Instant received) {
        LocalDate day=received.atZone(ZoneOffset.UTC).toLocalDate();
        String name="metric_receipts_"+day.format(DateTimeFormatter.BASIC_ISO_DATE);
        if (jdbc.queryForObject("SELECT to_regclass(?) IS NOT NULL",Boolean.class,name)) return;
        jdbc.execute("CREATE TABLE IF NOT EXISTS "+name+" PARTITION OF metric_receipts FOR VALUES FROM ('"+day+" 00:00:00+00') TO ('"+day.plusDays(1)+" 00:00:00+00')");
    }

    /**
     * 合并同一分钟/原因的无值审计，将身份摘要链和数量持久化后才允许删墓碑。
     * @param receipt 即将删除的终态身份
     */
    private void audit(Receipt receipt) {
        Instant minute=receipt.terminalAt().truncatedTo(java.time.temporal.ChronoUnit.MINUTES);
        String combined=MetricPointIdentity.digest(receipt.point().key()+receipt.contentHash());
        jdbc.update("""
                INSERT INTO metric_terminal_audits(agent_id,audit_minute,reason,status,storage_outcome,point_count,identity_digest)
                VALUES (?,?,?,?,?,1,?) ON CONFLICT(agent_id,audit_minute,reason,status,storage_outcome) DO UPDATE
                SET point_count=metric_terminal_audits.point_count+1,
                  identity_digest=encode(sha256(convert_to(metric_terminal_audits.identity_digest||excluded.identity_digest,'UTF8')),'hex')
                """,receipt.agentId(),Timestamp.from(minute),receipt.reason(),receipt.status(),receipt.storageOutcome(),combined);
    }

    /**
     * 映射严格无指标数值的数据库投影。
     * @param row 当前元数据行
     * @param index 行序号，映射不依赖该值
     * @return 精确身份及状态快照
     * @throws SQLException 数据库元数据不可读取
     */
    private Receipt receiptRow(ResultSet row,int index) throws SQLException {
        MetricPointIdentity.PointKey point=new MetricPointIdentity.PointKey(row.getString("canonical_labels"),row.getLong("collected_at"),row.getString("point_key"),row.getString("series_key"));
        return new Receipt(point,row.getString("content_hash"),row.getObject("host_id",UUID.class),row.getObject("agent_id",UUID.class),
                row.getString("recovery_generation"),row.getLong("credential_version"),instant(row,"first_received_at"),row.getLong("first_sample_age_ms"),
                Set.copyOf(Arrays.asList((String[])row.getArray("quality").getArray())),row.getString("status"),row.getString("reason"),row.getString("storage_outcome"),
                instant(row,"retry_until"),instant(row,"hard_deadline"),instant(row,"protect_until"),instant(row,"first_confirmed_at"),instant(row,"terminal_at"),
                row.getLong("row_version"),row.getInt("reconciliation_attempts"),instant(row,"db_now"));
    }

    /**
     * 保留未发生确认/终结时刻的空语义。
     * @param row 数据库行
     * @param column 固定时间字段
     * @return 可空 UTC 时刻
     * @throws SQLException 字段不可读取
     */
    private static Instant instant(ResultSet row,String column) throws SQLException {
        Timestamp timestamp=row.getTimestamp(column); return timestamp==null ? null : timestamp.toInstant();
    }

    /**
     * 返回同点异值或同关联异点的固定冲突，不回显数值。
     * @return 永久冲突错误
     */
    private static ApiException conflict() { return new ApiException("METRIC_POINT_CONFLICT","同一指标点或采样关联存在内容冲突",HttpStatus.CONFLICT); }
}
