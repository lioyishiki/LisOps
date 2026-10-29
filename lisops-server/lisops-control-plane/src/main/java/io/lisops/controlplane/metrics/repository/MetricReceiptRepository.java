package io.lisops.controlplane.metrics.repository;

import io.lisops.contracts.EntityId;
import io.lisops.controlplane.metrics.dto.MetricPersistenceCommands.Availability;
import io.lisops.controlplane.metrics.dto.MetricPersistenceCommands.TerminalAudit;
import io.lisops.controlplane.metrics.dto.MetricPersistenceCommands.Version;
import io.lisops.controlplane.metrics.dto.MetricPersistenceRows.ReceiptRow;
import io.lisops.controlplane.metrics.dto.MetricPointTypes;
import io.lisops.controlplane.metrics.entity.MetricPointEntity;
import io.lisops.controlplane.metrics.mapper.MetricReceiptMapper;
import io.lisops.controlplane.metrics.service.MetricDimensionRegistry;
import io.lisops.controlplane.metrics.service.impl.MetricIdentityGuard;
import io.lisops.controlplane.metrics.validation.MetricPointIdentity;
import io.lisops.controlplane.metrics.validation.MetricQualityPolicy;
import io.lisops.foundation.http.ApiException;
import io.lisops.foundation.metrics.MetricTypes;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

/** 仅持久化点身份、内容摘要和接收状态，以数据库当前时刻执行不可逆期限裁决。 */
@Repository
public class MetricReceiptRepository {
    private final MetricReceiptMapper mapper;
    private final TransactionTemplate transactions;
    private final MetricDimensionRegistry registry;
    private final MetricIdentityGuard identities;

    /**
     * 注入接收事务和授权边界，VM 调用不属于该事务。
     * @param mapper 参与原业务事务的持久化映射
     * @param transactions 短事务执行器
     * @param registry 有界系列与维度账
     * @param identities 当前身份校验
     */
    public MetricReceiptRepository(MetricReceiptMapper mapper,TransactionTemplate transactions,MetricDimensionRegistry registry,MetricIdentityGuard identities) {
        this.mapper=mapper; this.transactions=transactions; this.registry=registry; this.identities=identities;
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
    public record Receipt(MetricPointTypes.PointKey point,String contentHash,EntityId hostId,EntityId agentId,String recoveryGeneration,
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
        mapper.bindStorageHash(receipt.point().key(),storageHash);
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
        mapper.insert(new MetricPointEntity(reservation.point().key(),series.key(),series.labels(),reservation.point().collectedAt(),
                reservation.hash(),reservation.request().hostId(),reservation.request().agentId(),reservation.request().recoveryGeneration(),
                reservation.request().credentialVersion(),received,reservation.storageHash()));
        mapper.insertReceipt(reservation.point().key(),received,reservation.ageMs(),String.join(",",MetricQualityPolicy.quality(reservation.point().collectedAt(),reservation.ageMs(),received)));
    }

    /**
     * 关联 sampleId 并限制同一点恶意更换关联的资源放大，不改变逻辑身份。
     * @param receipt 当前接收元数据
     * @param sampleId 跨重试稳定的关联
     */
    private void associate(Receipt receipt,UUID sampleId) {
        List<String> prior=mapper.associationKeys(receipt.agentId(),sampleId);
        if (!prior.isEmpty()) { if (!prior.getFirst().equals(receipt.point().key())) throw conflict(); return; }
        Long associations=mapper.associationCount(receipt.point().key());
        if (associations!=null && associations>=64) throw new ApiException("METRIC_ASSOCIATION_BUDGET","指标关联数量超过限制",HttpStatus.TOO_MANY_REQUESTS);
        mapper.insertAssociation(receipt.agentId(),sampleId,receipt.point().key());
    }

    /**
     * VM 精确读回一致后，以数据库执行时刻和行版本提交确认。
     * @param receipt 发起 VM 检查时的版本快照
     * @return 本次 CAS 确认成功时为 true；到期、失效或并发输掉时为 false
     */
    public boolean confirm(Receipt receipt) {
        return Boolean.TRUE.equals(transactions.execute(status->{
            mapper.setLockTimeout();
            expire(receipt.point().key());
            if (!identities.lockActive(receipt)) return false;
            boolean confirmed=mapper.confirm(versionOf(receipt))==1;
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
            mapper.setLockTimeout();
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
        mapper.expireSnapshots(pointKeys(snapshots));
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
        mapper.confirmSnapshots(active.stream().map(MetricReceiptRepository::versionOf).toList());
    }

    /**
     * 一次读取整批的持久裁决，CAS 输掉或身份失效时也不能以输入快照伪造成功。
     * @param snapshots 本次确认涉及的原始点
     * @return 当前持久状态，按点键排序
     */
    private List<Receipt> findSnapshots(List<Receipt> snapshots) {
        return mapper.findSnapshots(pointKeys(snapshots)).stream().map(MetricReceiptRepository::receiptRow).toList();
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
    private static List<String> pointKeys(List<Receipt> snapshots) { return snapshots.stream().map(receipt->receipt.point().key()).toList(); }

    /**
     * 将领域回执收敛为条件 SQL 所需的最小版本合同。
     * @param receipt 原持久回执快照
     * @return 精确点键、首次时间和原行版本
     */
    private static Version versionOf(Receipt receipt) { return new Version(receipt.point().key(),receipt.firstReceivedAt(),receipt.version()); }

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
    private record ConfirmationIdentity(EntityId hostId,EntityId agentId,long credentialVersion,String recoveryGeneration) {}

    /**
     * 到期 CAS 无需 payload 和摘要，可独立于 VM 健康执行。
     * @param pointKey 原始点键
     * @return 成功转换的行数
     */
    public int expire(String pointKey) {
        return mapper.expire(pointKey);
    }

    /**
     * 保留异值冲突的原 hash，不覆盖 VM 或既有终态。
     * @param receipt 检查时的元数据
     * @return 本次冲突 CAS 是否获胜
     */
    public boolean rejectConflict(Receipt receipt) {
        expire(receipt.point().key());
        return mapper.rejectConflict(versionOf(receipt))==1;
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
        mapper.schedule(versionOf(receipt),reason,outcome,delay);
        expire(receipt.point().key());
    }

    /**
     * 根据精确键读取接收元数据。
     * @param pointKey 固定点键
     * @return 零或一条元数据
     */
    public List<Receipt> find(String pointKey) { return mapper.find(pointKey).stream().map(MetricReceiptRepository::receiptRow).toList(); }

    /**
     * 查询一个固定系列的接收元数据，窗口严格半开且没有数值投影。
     * @param seriesKey 规范系列键
     * @param from 包含的毫秒起点
     * @param to 不包含的毫秒终点
     * @return 有界元数据，超限由调用方明确拒绝
     */
    public List<Receipt> window(String seriesKey,long from,long to) {
        return mapper.window(seriesKey,from,to).stream().map(MetricReceiptRepository::receiptRow).toList();
    }

    /**
     * 领取有界只读对账任务，跨 VM 调用不保留事务和行锁。
     * @param limit 本批上限，不超过二百
     * @return 已增加版本并占用五秒检查租约的元数据
     */
    public List<Receipt> claimDue(int limit) {
        return transactions.execute(status->{
            List<String> keys=mapper.claimDue(Math.min(limit,200));
            for (String key:keys) mapper.leaseCheck(key);
            return keys.stream().flatMap(key->find(key).stream()).toList();
        });
    }

    /**
     * 分批硬终结，和确认 CAS 只有一个能够获胜。
     * @return 本批持久终结数量
     */
    public int expireBatch() {
        return mapper.expireBatch();
    }

    /**
     * 清理只作用于保护期结束的终态，先同事务持久无值聚合审计。
     * @return 本批物理清理身份数
     */
    public int cleanupBatch() {
        return transactions.execute(status->{
            mapper.setLockTimeout();
            registry.lockBudget();
            List<Receipt> receipts=mapper.cleanupCandidates().stream().map(MetricReceiptRepository::receiptRow).toList();
            for (Receipt receipt:receipts) {
                audit(receipt);
                mapper.deleteAssociations(receipt.point().key());
                mapper.deleteReceipt(receipt.point().key(),receipt.firstReceivedAt());
                mapper.deleteById(receipt.point().key());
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
            mapper.setLockTimeout();
            registry.lockBudget();
            // 与预留共用预算锁；五类父记录各至多二百，原级联子记录由 SQL 显式清理。
            int cleared=mapper.cleanupDiscardSummaries();
            cleared+=mapper.cleanupTerminalAudits();
            cleared+=mapper.cleanupInputAudits();
            cleared+=mapper.cleanupRetiredGenerations();
            cleared+=mapper.cleanupSeries();
            dropEmptyPartitions();
            return cleared;
        });
    }

    /** 通过受限数据库函数清理旧空分区，运行账号不持有表所有权或通用 DDL 权限。 */
    private void dropEmptyPartitions() {
        mapper.dropEmptyPartitions();
    }

    /**
     * 获取真实数据库当前时间，禁止用事务开始时间进行期限确认。
     * @return clock_timestamp 的当前时刻
     */
    public Instant databaseNow() { return mapper.databaseNow(); }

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
        return Set.copyOf(mapper.unavailableReasons(seriesKey,from,to));
    }

    /**
     * 单调更新无值可用性；同采样毫秒的真实确认可以取代先前不可用提示。
     * @param observation 无值最新状态
     */
    private void saveAvailability(Availability observation) {
        mapper.saveAvailability(observation,String.join(",",observation.quality()));
    }

    /**
     * 聚合拒绝观测审计，每探针每分钟至多一行，明确不计作成功/终态逻辑身份数。
     * @param agentId 当前可信探针
     * @param sampleId 可空采样关联
     * @param reason 固定拒绝原因
     */
    public void auditInput(EntityId agentId,UUID sampleId,String reason) {
        String identity=MetricPointIdentity.digest(agentId+"\n"+sampleId+"\n"+reason);
        mapper.auditInput(agentId,reason,identity);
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
        mapper.ensurePartition(received.atZone(ZoneOffset.UTC).toLocalDate());
    }

    /**
     * 合并同一分钟/原因的无值审计，将身份摘要链和数量持久化后才允许删墓碑。
     * @param receipt 即将删除的终态身份
     */
    private void audit(Receipt receipt) {
        Instant minute=receipt.terminalAt().truncatedTo(java.time.temporal.ChronoUnit.MINUTES);
        String combined=MetricPointIdentity.digest(receipt.point().key()+receipt.contentHash());
        mapper.auditTerminal(new TerminalAudit(receipt.agentId(),minute,receipt.reason(),receipt.status(),receipt.storageOutcome(),combined));
    }

    /**
     * 将联表的无值持久化投影还原为现有领域回执，不改变可空确认和终态时间。
     * @param row MyBatis 已类型化的数据库投影
     * @return 精确点身份和当前接收裁决
     */
    private static Receipt receiptRow(ReceiptRow row) {
        var point=new MetricPointTypes.PointKey(row.canonicalLabels(),row.collectedAt(),row.pointKey(),row.seriesKey());
        return new Receipt(point,row.contentHash(),row.hostId(),row.agentId(),row.recoveryGeneration(),row.credentialVersion(),
                row.firstReceivedAt(),row.firstSampleAgeMs(),Set.copyOf(Arrays.asList(row.quality())),row.status(),row.reason(),
                row.storageOutcome(),row.retryUntil(),row.hardDeadline(),row.protectUntil(),row.firstConfirmedAt(),row.terminalAt(),
                row.rowVersion(),row.reconciliationAttempts(),row.dbNow(),row.storageHash());
    }

    /**
     * 返回同点异值或同关联异点的固定冲突，不回显数值。
     * @return 永久冲突错误
     */
    private static ApiException conflict() { return new ApiException("METRIC_POINT_CONFLICT","同一指标点或采样关联存在内容冲突",HttpStatus.CONFLICT); }
}
