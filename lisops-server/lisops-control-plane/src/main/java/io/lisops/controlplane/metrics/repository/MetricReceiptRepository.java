package io.lisops.controlplane.metrics.repository;

import io.lisops.controlplane.metrics.dto.MetricPointTypes;
import io.lisops.controlplane.metrics.service.MetricDimensionRegistry;
import io.lisops.controlplane.metrics.service.impl.MetricIdentityGuard;
import io.lisops.controlplane.metrics.validation.MetricPointIdentity;
import io.lisops.controlplane.metrics.validation.MetricQualityPolicy;
import io.lisops.foundation.http.ApiException;
import io.lisops.foundation.metrics.MetricTypes;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.TransactionStatus;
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
     * @param storageHash 可空的 VM 编码摘要；旧行必须由相同原始内容重传补齐
     */
    public record Receipt(MetricPointTypes.PointKey point,String contentHash,UUID hostId,UUID agentId,String recoveryGeneration,
                          long credentialVersion,Instant firstReceivedAt,long sampleAgeMs,Set<String> quality,String status,String reason,
                          String storageOutcome,Instant retryUntil,Instant hardDeadline,Instant protectUntil,Instant firstConfirmedAt,
                          Instant terminalAt,long version,int attempts,Instant dbNow,String storageHash) {}

    /**
     * 首次预留所需的不可变身份与摘要，数值只停留调用栈，不进入该请求。
     * @param request 当前机器身份上下文
     * @param sampleId 原采样关联
     * @param series 规范系列请求
     * @param point 精确点键
     * @param hash 内容摘要
     * @param ageMs 当前首次采样年龄
     * @param storageHash 原始数值经过锁定 VM 编码后的摘要，不包含数值
     */
    public record Reserve(MetricTypes.Ingest request,UUID sampleId,MetricTypes.Series series,MetricPointTypes.PointKey point,
                          String hash,long ageMs,String storageHash) {}

    /**
     * 在同一事务中预留身份和关联，重传不会延长任何期限。
     * @param reservation 仅含摘要的预留输入
     * @return 当前持久接收状态
     * @throws ApiException 同点异值、关联复用或背压水位超限
     */
    public Receipt reserve(Reserve reservation) {
        return transactions.execute(status->{
            registry.lockBudget();
            return reserveLocked(reservation);
        });
    }

    /**
     * 在共享预算锁下批量预留，逐点保存点隔离拒绝，外层事务提交成功后才交付结果。
     * @param reservations 最多二十个已通过输入边界校验的预留请求
     * @return 与输入顺序一致的逐点持久结果或明确失败
     * @throws IllegalArgumentException 一次预留超过二十点
     */
    public List<ReservationResult> reserveBatch(List<Reserve> reservations) {
        if (reservations.size()>20) throw new IllegalArgumentException("METRIC_RESERVATION_BATCH_TOO_LARGE");
        if (reservations.isEmpty()) return List.of();
        List<Reserve> batch=List.copyOf(reservations);
        return transactions.execute(status->{
            registry.lockBudget();
            List<ReservationResult> reserved=new ArrayList<>(batch.size());
            for (Reserve reservation:batch) reserved.add(reserveAtSavepoint(status,reservation));
            return List.copyOf(reserved);
        });
    }

    /**
     * 单点结果只在整批事务成功提交后可见，失败项不会携带可被误当成功的接收快照。
     * @param reservation 原始采样预留关联
     * @param receipt 成功预留的持久状态，失败时为空
     * @param failure 本点业务或数据库拒绝，成功时为空
     */
    public record ReservationResult(Reserve reservation,Receipt receipt,RuntimeException failure) {}

    /**
     * 回滚单点写入并恢复 PostgreSQL 事务可用状态，其余点可继续独立核验和预留。
     * @param transaction 持有全局预算锁的外层事务
     * @param reservation 当前单点预留
     * @return 本点成功或明确失败，不掩盖外层提交故障
     */
    private ReservationResult reserveAtSavepoint(TransactionStatus transaction,Reserve reservation) {
        Object savepoint=transaction.createSavepoint();
        try { return new ReservationResult(reservation,reserveLocked(reservation),null); }
        catch (ApiException | DataAccessException rejected) {
            transaction.rollbackToSavepoint(savepoint);
            return new ReservationResult(reservation,null,rejected);
        } finally { transaction.releaseSavepoint(savepoint); }
    }

    /**
     * 复用已持有的预算锁，保留逐点身份、原始摘要、关联和数据库执行时刻的期限裁决。
     * @param reservation 当前有界事务内的单点预留
     * @return 本点当前状态，只有元数据实际变化后才重新读取
     */
    private Receipt reserveLocked(Reserve reservation) {
        registry.requireRegistered(reservation.request().hostId(),reservation.request().agentId(),reservation.series());
        List<Receipt> existing=find(reservation.point().key());
        Receipt receipt;
        if (existing.isEmpty()) { create(reservation); receipt=find(reservation.point().key()).getFirst(); }
        else receipt=existing.getFirst();
        if (!receipt.point().equals(reservation.point()) || !receipt.contentHash().equals(reservation.hash())) throw conflict();
        boolean rebound=bindStorageHash(receipt,reservation.storageHash());
        associate(receipt,reservation.sampleId());
        boolean expired=expire(receipt.point().key())>0;
        return rebound || expired ? find(receipt.point().key()).getFirst() : receipt;
    }

    /**
     * 仅在原始全精度摘要匹配后补齐历史存储摘要，并拒绝不同编码合同覆盖既有摘要。
     * @param receipt 已核对原始内容的持久身份
     * @param storageHash 当前锁定 VM 编码的摘要
     * @return 历史空摘要执行过绑定时为 true，调用者须重读实际状态
     * @throws ApiException 存储编码摘要与首次绑定不一致
     */
    private boolean bindStorageHash(Receipt receipt,String storageHash) {
        if (receipt.storageHash()!=null && !receipt.storageHash().equals(storageHash)) throw conflict();
        if (receipt.storageHash()!=null) return false;
        jdbc.update("UPDATE metric_point_keys SET storage_hash=? WHERE point_key=? AND storage_hash IS NULL",storageHash,receipt.point().key());
        return true;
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
        MetricPointTypes.SeriesKey series=registry.reserveSeries(reservation.request().hostId(),reservation.request().agentId(),reservation.series());
        ensurePartition(received);
        jdbc.update("""
                INSERT INTO metric_point_keys(point_key,series_key,canonical_labels,collected_at,content_hash,host_id,agent_id,
                  recovery_generation,credential_version,first_received_at,storage_hash) VALUES (?,?,?,?,?,?,?,?,?,?,?)
                """,reservation.point().key(),series.key(),series.labels(),reservation.point().collectedAt(),reservation.hash(),
                reservation.request().hostId(),reservation.request().agentId(),reservation.request().recoveryGeneration(),
                reservation.request().credentialVersion(),Timestamp.from(received),reservation.storageHash());
        jdbc.update("""
                INSERT INTO metric_receipts(point_key,first_received_at,first_sample_age_ms,quality,retry_until,hard_deadline,protect_until,next_check_at)
                VALUES (?,?,?,string_to_array(?,','),?::timestamptz+interval '10 minutes',?::timestamptz+interval '15 minutes',?::timestamptz+interval '7 days 10 minutes',?)
                """,reservation.point().key(),Timestamp.from(received),reservation.ageMs(),String.join(",",MetricQualityPolicy.quality(reservation.point().collectedAt(),reservation.ageMs(),received)),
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
     * 在一个最多二十点的短事务中提交原点核验后的确认，减少逐点同步提交的磁盘等待。
     * @param snapshots 已在事务外完成 VM 精确核验的版本快照
     * @return 事务成功提交后的当前持久状态，以点键排序，不保证输入顺序
     * @throws IllegalArgumentException 一次提交超过二十点
     */
    public List<Receipt> confirmBatch(List<Receipt> snapshots) {
        if (snapshots.size()>20) throw new IllegalArgumentException("METRIC_CONFIRMATION_BATCH_TOO_LARGE");
        if (snapshots.isEmpty()) return List.of();
        List<Receipt> batch=List.copyOf(snapshots);
        return transactions.execute(status->{
            jdbc.execute("SET LOCAL lock_timeout='100ms'");
            expireSnapshots(batch);
            confirmSnapshots(activeSnapshots(batch));
            List<Receipt> current=findSnapshots(batch);
            recordLatestAvailable(current);
            return List.copyOf(current);
        });
    }

    /**
     * 对整个有界批次先执行不可逆硬终结，不借用输入快照中的陈旧数据库时间。
     * @param snapshots 本事务最多二十个原始快照
     */
    private void expireSnapshots(List<Receipt> snapshots) {
        jdbc.update("""
                UPDATE metric_receipts SET status='REJECTED',reason='UNCONFIRMED_EXPIRED',
                  terminal_at=clock_timestamp(),row_version=row_version+1
                WHERE point_key IN (%s) AND status='PENDING' AND clock_timestamp()>=hard_deadline
                """.formatted(placeholders(snapshots.size())),pointKeys(snapshots));
    }

    /**
     * 按固定身份顺序加共享锁，同一凭据组仅锁一次，避免混合批次形成相反加锁顺序。
     * @param snapshots 已经过期终结检查的输入快照
     * @return 当前身份仍有效的原始版本快照，失效组不参与确认
     */
    private List<Receipt> activeSnapshots(List<Receipt> snapshots) {
        Map<ConfirmationIdentity,Receipt> representatives=new LinkedHashMap<>();
        snapshots.stream().sorted(Comparator.comparing(Receipt::hostId).thenComparing(Receipt::agentId)
                .thenComparingLong(Receipt::credentialVersion).thenComparing(Receipt::recoveryGeneration))
                .forEach(receipt->representatives.putIfAbsent(confirmationIdentity(receipt),receipt));
        Set<ConfirmationIdentity> active=new HashSet<>();
        representatives.forEach((identity,receipt)->{ if (identities.lockActive(receipt)) active.add(identity); });
        return snapshots.stream().filter(receipt->active.contains(confirmationIdentity(receipt))).toList();
    }

    /**
     * 以输入版本逐行 CAS，数据库执行时刻及既有触发器共同守住确认期限。
     * @param active 已持有身份共享锁的至多二十个快照
     */
    private void confirmSnapshots(List<Receipt> active) {
        if (active.isEmpty()) return;
        List<Object> expected=new ArrayList<>(active.size()*3);
        for (Receipt receipt:active) {
            expected.add(receipt.point().key()); expected.add(Timestamp.from(receipt.firstReceivedAt())); expected.add(receipt.version());
        }
        String rows=String.join(",",Collections.nCopies(active.size(),"(?::char(64),?::timestamptz,?::bigint)"));
        jdbc.update("""
                UPDATE metric_receipts r SET status='CONFIRMED',reason='VM_EXACT_POINT_CONFIRMED',storage_outcome='MATCH',
                  first_confirmed_at=clock_timestamp(),terminal_at=clock_timestamp(),row_version=r.row_version+1
                FROM (VALUES %s) expected(point_key,first_received_at,row_version)
                WHERE r.point_key=expected.point_key AND r.first_received_at=expected.first_received_at
                  AND r.status='PENDING' AND r.row_version=expected.row_version AND clock_timestamp()<r.hard_deadline
                """.formatted(rows),expected.toArray());
    }

    /**
     * 一次读取整批的持久裁决，CAS 输掉或身份失效时也不能以输入快照伪造成功。
     * @param snapshots 本次确认涉及的原始点
     * @return 当前持久状态，按点键排序
     */
    private List<Receipt> findSnapshots(List<Receipt> snapshots) {
        return jdbc.query(PROJECTION+"WHERE k.point_key IN ("+placeholders(snapshots.size())+") ORDER BY k.point_key",
                this::receiptRow,pointKeys(snapshots));
    }

    /**
     * 一个系列仅投影本批最新可用观测，其余逐点确认状态仍全部独立保存。
     * @param current 本事务读取的当前持久状态
     */
    private void recordLatestAvailable(List<Receipt> current) {
        Map<String,Receipt> latest=new LinkedHashMap<>();
        current.stream().filter(MetricReceiptRepository::realtimeEligible).forEach(receipt->latest.merge(
                receipt.point().seriesKey(),receipt,(prior,next)->next.point().collectedAt()>prior.point().collectedAt() ? next : prior));
        latest.values().forEach(this::recordAvailable);
    }

    /**
     * 将固定点键作为 SQL 参数传递，不将身份内容拼接成 SQL。
     * @param snapshots 有界接收快照
     * @return 与占位符一一对应的点键参数
     */
    private static Object[] pointKeys(List<Receipt> snapshots) { return snapshots.stream().map(receipt->receipt.point().key()).toArray(); }

    /**
     * 只由有界列表长度生成 JDBC 占位符，长度不包含任何用户 SQL 内容。
     * @param count 本批参数数量
     * @return 逗号分隔的参数占位符
     */
    private static String placeholders(int count) { return String.join(",",Collections.nCopies(count,"?")); }

    /**
     * 提取共享身份锁的不可变分组键，凭据版本或恢复代际变化不得复用旧锁结论。
     * @param receipt 首次接收绑定的身份快照
     * @return 精确共享锁分组键
     */
    private static ConfirmationIdentity confirmationIdentity(Receipt receipt) {
        return new ConfirmationIdentity(receipt.hostId(),receipt.agentId(),receipt.credentialVersion(),receipt.recoveryGeneration());
    }

    /**
     * 一组共享锁覆盖的精确身份边界。
     * @param hostId 接收绑定的主机
     * @param agentId 接收绑定的探针
     * @param credentialVersion 首次接收凭据版本
     * @param recoveryGeneration 首次接收恢复代际
     */
    private record ConfirmationIdentity(UUID hostId,UUID agentId,long credentialVersion,String recoveryGeneration) {}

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

    /** 通过受限数据库函数清理旧空分区，运行账号不持有表所有权或通用 DDL 权限。 */
    private void dropEmptyPartitions() {
        jdbc.queryForObject("SELECT drop_expired_metric_receipt_partitions()",Integer.class);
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
            Set<String> quality=MetricQualityPolicy.quality(sample.collectedAt(),sample.sampleAgeMs(),received);
            if (quality.contains("CLOCK_AHEAD") || quality.contains("CLOCK_SKEW") || quality.contains("BACKFILL")) return;
            saveAvailability(new Availability(canonical.key(),sample.collectedAt(),received,"UNAVAILABLE",sample.reason(),quality));
        });
    }

    /**
     * 已确认新实时点清除旧的不可用提示，迟到补传不会回滚最新可用性。
     * @param receipt 已确认接收元数据
     */
    public void recordAvailable(Receipt receipt) {
        if (!realtimeEligible(receipt)) return;
        saveAvailability(new Availability(receipt.point().seriesKey(),receipt.point().collectedAt(),receipt.firstReceivedAt(),"AVAILABLE",null,receipt.quality()));
    }

    /**
     * 共享既有实时资格判断，迟到补传不得成为批量或单点可用性投影。
     * @param receipt 当前持久接收状态
     * @return 已及时确认且原始质量为 GOOD 时为 true
     */
    private static boolean realtimeEligible(Receipt receipt) {
        return receipt.status().equals("CONFIRMED") && receipt.quality().equals(Set.of("GOOD"))
                && receipt.sampleAgeMs()+java.time.Duration.between(receipt.firstReceivedAt(),receipt.firstConfirmedAt()).toMillis()<=30000;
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
     * 仅请求数据库首次接收日的受限分区，跨 UTC 午夜时允许创建前一日分区。
     * @param received 数据库首次接收时间
     */
    private void ensurePartition(Instant received) {
        jdbc.queryForObject("SELECT ensure_metric_receipt_partition(?)",Object.class,
                java.sql.Date.valueOf(received.atZone(ZoneOffset.UTC).toLocalDate()));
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
        MetricPointTypes.PointKey point=new MetricPointTypes.PointKey(row.getString("canonical_labels"),row.getLong("collected_at"),row.getString("point_key"),row.getString("series_key"));
        return new Receipt(point,row.getString("content_hash"),row.getObject("host_id",UUID.class),row.getObject("agent_id",UUID.class),
                row.getString("recovery_generation"),row.getLong("credential_version"),instant(row,"first_received_at"),row.getLong("first_sample_age_ms"),
                Set.copyOf(Arrays.asList((String[])row.getArray("quality").getArray())),row.getString("status"),row.getString("reason"),row.getString("storage_outcome"),
                instant(row,"retry_until"),instant(row,"hard_deadline"),instant(row,"protect_until"),instant(row,"first_confirmed_at"),instant(row,"terminal_at"),
                row.getLong("row_version"),row.getInt("reconciliation_attempts"),instant(row,"db_now"),row.getString("storage_hash"));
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
