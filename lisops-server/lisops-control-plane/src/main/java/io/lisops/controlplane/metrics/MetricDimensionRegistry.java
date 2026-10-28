package io.lisops.controlplane.metrics;

import io.lisops.foundation.http.ApiException;
import io.lisops.foundation.metrics.MetricCatalog;
import io.lisops.foundation.metrics.MetricTypes;
import io.lisops.controlplane.audit.HostOperationChangeWriter;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/** 保存显式批准的有限采集映射，在登记及首次系列接收时执行同一基数账。 */
@Service
public class MetricDimensionRegistry {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final MetricIdentityGuard identities;
    private final HostOperationChangeWriter changes;

    /**
     * 注入事务化登记和身份权威。
     * @param jdbc 权威登记数据库
     * @param transactions 短事务执行器
     * @param identities 主机探针绑定校验
     * @param changes 与登记同事务的真实平台变更记录
     */
    public MetricDimensionRegistry(JdbcTemplate jdbc,TransactionTemplate transactions,MetricIdentityGuard identities,HostOperationChangeWriter changes) {
        this.jdbc=jdbc; this.transactions=transactions; this.identities=identities; this.changes=changes;
    }

    /**
     * 登记请求，路径和设备身份只进入权限保护的登记元数据，不进入 labels。
     * @param agentId 主机下的目标探针
     * @param dimension mount 或 device
     * @param alias 稳定有限别名
     * @param canonicalTarget 规范绝对挂载或批准网络接口/聚合
     * @param deviceIdentity 真实且稳定的设备身份
     * @param filesystemBytes 测试文件系统明确容量，其余可空
     */
    public record Register(@NotNull UUID agentId,@NotBlank String dimension,@NotBlank String alias,
                           @NotBlank String canonicalTarget,@NotBlank String deviceIdentity,Long filesystemBytes) {}

    /**
     * 已批准的不可变映射。
     * @param dimension 维度名称
     * @param alias 稳定别名
     * @param canonicalTarget 规范采集目标
     * @param deviceIdentity 登记设备身份
     * @param filesystemBytes 可选文件系统容量
     * @param registeredAt 数据库登记时刻
     */
    public record Registration(String dimension,String alias,String canonicalTarget,String deviceIdentity,Long filesystemBytes,Instant registeredAt) {}

    /**
     * 基数和未决预算快照，应用配额固定保留，不借用共享余量。
     * @param perAgentSeries 仍在保护期的探针系列
     * @param perAgentLimit 探针上限
     * @param fleetHostSeries 所有宿主系列
     * @param fleetHostLimit 宿主独立上限
     * @param appReserved 应用保留配额
     * @param vmLimit VM 总上限
     * @param pendingRows 尚未终结的身份数
     * @param pendingRowsLimit 首版未决上限
     * @param pendingBytes 含索引保守预算的未决字节数
     * @param oldestPendingAgeSeconds 最旧未决年龄，空时为零
     * @param overduePending 是否存在已越过硬期限尚未终结的元数据
     * @param newIdentityPaused 是否达到新身份背压水位
     */
    public record Budget(long perAgentSeries,int perAgentLimit,long fleetHostSeries,int fleetHostLimit,int appReserved,
                         int vmLimit,long pendingRows,int pendingRowsLimit,long pendingBytes,long oldestPendingAgeSeconds,
                         boolean overduePending,boolean newIdentityPaused) {}

    /**
     * 返回当前主机绑定探针的有限映射。
     * @param hostId 授权主机
     * @param agentId 当前探针
     * @return 已批准映射，空表示尚未允许维度采集
     */
    public List<Registration> registrations(UUID hostId,UUID agentId) {
        identities.requireActive(hostId,agentId);
        return jdbc.query("SELECT * FROM metric_dimension_registrations WHERE host_id=? AND agent_id=? ORDER BY dimension,alias",
                (row,index)->new Registration(row.getString("dimension"),row.getString("alias"),row.getString("canonical_target"),
                        row.getString("device_identity"),(Long)row.getObject("filesystem_bytes"),row.getTimestamp("registered_at").toInstant()),hostId,agentId);
    }

    /**
     * 验证目录、身份及明确登记，拒绝未知别名。
     * @param hostId 授权主机
     * @param agentId 明确探针
     * @param series 固定指标和维度
     */
    public void requireRegistered(UUID hostId,UUID agentId,MetricTypes.Series series) {
        MetricCatalog.validate(series); identities.requireActive(hostId,agentId);
        for (var dimension:series.dimensions().entrySet()) {
            Integer count=jdbc.queryForObject("SELECT count(*) FROM metric_dimension_registrations WHERE host_id=? AND agent_id=? AND dimension=? AND alias=?",
                    Integer.class,hostId,agentId,dimension.getKey(),dimension.getValue());
            if (count==null || count!=1) throw rejected("METRIC_DIMENSION_NOT_REGISTERED");
        }
    }

    /**
     * 登记不可变映射并预留实际新增系列，同一事务防止多实例超配。
     * @param hostId 当前授权主机
     * @param request 经过边界约束的登记
     * @return 新建或相同内容重放的映射
     */
    public Registration register(UUID hostId,Register request) {
        validate(request); identities.requireActive(hostId,request.agentId());
        return transactions.execute(status->{
            lockBudget();
            List<Registration> existing=registrations(hostId,request.agentId()).stream()
                    .filter(registration->registration.dimension().equals(request.dimension()) && registration.alias().equals(request.alias())).toList();
            if (!existing.isEmpty()) { verifySame(existing.getFirst(),request); return existing.getFirst(); }
            jdbc.update("INSERT INTO metric_dimension_registrations(host_id,agent_id,dimension,alias,canonical_target,device_identity,filesystem_bytes) VALUES (?,?,?,?,?,?,?)",
                    hostId,request.agentId(),request.dimension(),request.alias(),request.canonicalTarget(),request.deviceIdentity(),request.filesystemBytes());
            for (var definition:MetricCatalog.all()) if (definition.dimensions().contains(request.dimension())) {
                reserveSeries(hostId,request.agentId(),new MetricTypes.Series(definition.name(),Map.of(request.dimension(),request.alias())));
            }
            changes.record(hostId,"metric-dimension:register",request.agentId(),Map.of("agentId",request.agentId(),"dimension",request.dimension(),"alias",request.alias()));
            return registrations(hostId,request.agentId()).stream().filter(registration->registration.dimension().equals(request.dimension())
                    && registration.alias().equals(request.alias())).findFirst().orElseThrow();
        });
    }

    /**
     * 在已经持有预算互斥锁的短事务中登记或延长系列保护，不删除旧身份成本。
     * @param hostId 可信主机
     * @param agentId 可信探针
     * @param series 目录固定系列
     * @return 规范系列键
     */
    public MetricPointIdentity.SeriesKey reserveSeries(UUID hostId,UUID agentId,MetricTypes.Series series) {
        MetricPointIdentity.SeriesKey canonical=MetricPointIdentity.series(hostId,agentId,series);
        List<String> existing=jdbc.query("SELECT canonical_labels FROM metric_series_registry WHERE series_key=?",(row,index)->row.getString(1),canonical.key());
        if (!existing.isEmpty() && !existing.getFirst().equals(canonical.labels())) throw rejected("METRIC_IDENTITY_COLLISION");
        // 已登记系列不增加基数；新点的未决背压仍由预留入口单独检查。
        if (existing.isEmpty()) {
            Budget budget=budget(hostId,agentId);
            if (budget.perAgentSeries()>=200 || budget.fleetHostSeries()>=2200) throw rejected("METRIC_SERIES_BUDGET_EXCEEDED");
        }
        jdbc.update("""
                INSERT INTO metric_series_registry(series_key,canonical_labels,host_id,agent_id,metric,retain_until)
                VALUES (?,?,?,?,?,clock_timestamp()+interval '7 days 10 minutes')
                ON CONFLICT(series_key) DO UPDATE SET retain_until=greatest(metric_series_registry.retain_until,excluded.retain_until)
                """,canonical.key(),canonical.labels(),hostId,agentId,series.metric());
        return canonical;
    }

    /**
     * 读取当前实际系列和未决数量，停止水位为冻结的百分之八十五。
     * @param hostId 授权主机，仅用于身份归属
     * @param agentId 明确探针
     * @return 预算快照
     */
    public Budget budget(UUID hostId,UUID agentId) {
        return jdbc.queryForObject("""
                SELECT (SELECT count(*) FROM metric_series_registry WHERE agent_id=?) AS agent_series,
                  (SELECT count(*) FROM metric_series_registry) AS fleet_series,
                  count(*) AS points,coalesce(sum(pg_column_size(r)+pg_column_size(k)+256),0) AS bytes,
                  coalesce(extract(epoch FROM clock_timestamp()-min(r.first_received_at)),0)::bigint AS age,
                  coalesce(bool_or(r.hard_deadline<=clock_timestamp()),false) AS overdue
                FROM metric_receipts r JOIN metric_point_keys k USING(point_key,first_received_at) WHERE r.status='PENDING'
                """,(row,index)->{
                    Pending pending=new Pending(row.getLong("points"),row.getLong("bytes"),row.getLong("age"),row.getBoolean("overdue"));
                    long pendingBytes=Math.max(pending.bytes(),pending.points()*3355L);
                    return new Budget(row.getLong("agent_series"),200,row.getLong("fleet_series"),2200,2000,5000,
                            pending.points(),20000,pendingBytes,pending.age(),pending.overdue(),
                            pending.points()>=17000 || pendingBytes>=57042534L || pending.overdue());
                },agentId);
    }

    /** 以统一事务锁串行化主机系列与未决预留，避免多实例各自低估配额。 */
    public void lockBudget() {
        jdbc.execute("SET LOCAL lock_timeout='100ms'");
        jdbc.execute("SELECT pg_advisory_xact_lock(1280267085)");
    }

    /**
     * 检查受控映射和测试挂载边界，保留普通 root 卷的合法监控。
     * @param request 外部登记输入
     * @throws ApiException 映射缺少固定身份、路径不规范或测试卷超限
     */
    private static void validate(Register request) {
        if (request==null || request.agentId()==null || !List.of("mount","device").contains(request.dimension())
                || request.alias()==null || !request.alias().matches("[a-z][a-z0-9_]{0,63}")) throw rejected("METRIC_REGISTRATION_INVALID");
        if (request.canonicalTarget()==null || request.canonicalTarget().length()>512 || request.canonicalTarget().contains("..")
                || request.deviceIdentity()==null || !request.deviceIdentity().matches("[A-Za-z0-9_:.{}\\\\/-]{1,256}")) throw rejected("METRIC_REGISTRATION_INVALID");
        if (request.canonicalTarget().codePoints().anyMatch(Character::isISOControl) || (request.filesystemBytes()!=null && request.filesystemBytes()<=0)) throw rejected("METRIC_REGISTRATION_INVALID");
        if (request.dimension().equals("mount") && !(request.canonicalTarget().startsWith("/") || request.canonicalTarget().matches("[A-Za-z]:[\\\\/].*"))) throw rejected("METRIC_MOUNT_NOT_CANONICAL");
        if (request.dimension().equals("device") && !request.canonicalTarget().matches("[A-Za-z0-9_.:-]{1,128}")) throw rejected("METRIC_NETWORK_TARGET_INVALID");
        if (request.alias().equals("ops_test") && (request.canonicalTarget().equals("/") || request.canonicalTarget().matches("[A-Za-z]:[\\\\/]?")
                || request.filesystemBytes()==null || request.filesystemBytes()<=0 || request.filesystemBytes()>268435456)) throw rejected("METRIC_TEST_MOUNT_INVALID");
    }

    /**
     * 同别名只允许完全相同的幂等重放，设备变化必须显式核查。
     * @param registered 原登记
     * @param request 本次登记
     */
    private static void verifySame(Registration registered,Register request) {
        if (!registered.canonicalTarget().equals(request.canonicalTarget()) || !registered.deviceIdentity().equals(request.deviceIdentity())
                || !java.util.Objects.equals(registered.filesystemBytes(),request.filesystemBytes())) throw rejected("METRIC_MAPPING_CHANGED");
    }

    /**
     * 返回固定映射拒绝，不回显路径。
     * @param reason 白名单错误码
     * @return 请求错误
     */
    private static ApiException rejected(String reason) { return new ApiException(reason,"指标目录、登记映射或容量预算不满足要求",HttpStatus.BAD_REQUEST); }

    /**
     * 当前未决资源快照。
     * @param points 未决身份数
     * @param bytes 元数据行大小和索引余量
     * @param age 最旧年龄
     * @param overdue 存在硬期限积压
     */
    private record Pending(long points,long bytes,long age,boolean overdue) {}
}
