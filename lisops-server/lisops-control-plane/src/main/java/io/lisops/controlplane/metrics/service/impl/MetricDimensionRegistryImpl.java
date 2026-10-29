package io.lisops.controlplane.metrics.service.impl;

import io.lisops.contracts.EntityId;
import io.lisops.controlplane.audit.service.HostOperationChangeWriter;
import io.lisops.controlplane.metrics.dto.MetricPersistenceRows.BudgetRow;
import io.lisops.controlplane.metrics.dto.MetricPointTypes;
import io.lisops.controlplane.metrics.dto.MetricRegistrationTypes.Budget;
import io.lisops.controlplane.metrics.dto.MetricRegistrationTypes.Register;
import io.lisops.controlplane.metrics.dto.MetricRegistrationTypes.Registration;
import io.lisops.controlplane.metrics.mapper.MetricDimensionMapper;
import io.lisops.controlplane.metrics.service.MetricDimensionRegistry;
import io.lisops.controlplane.metrics.validation.MetricPointIdentity;
import io.lisops.foundation.http.ApiException;
import io.lisops.foundation.metrics.MetricCatalog;
import io.lisops.foundation.metrics.MetricTypes;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/** 保存显式批准的有限采集映射，在登记及首次系列接收时执行同一基数账。 */
@Service("metricDimensionRegistry")
public class MetricDimensionRegistryImpl implements MetricDimensionRegistry {
    private final MetricDimensionMapper mapper;
    private final TransactionTemplate transactions;
    private final MetricIdentityGuard identities;
    private final HostOperationChangeWriter changes;

    /**
     * 注入事务化登记和身份权威。
     * @param mapper 参与原业务事务的持久化映射
     * @param transactions 短事务执行器
     * @param identities 主机探针绑定校验
     * @param changes 与登记同事务的真实平台变更记录
     */
    public MetricDimensionRegistryImpl(MetricDimensionMapper mapper,TransactionTemplate transactions,MetricIdentityGuard identities,HostOperationChangeWriter changes) {
        this.mapper=mapper; this.transactions=transactions; this.identities=identities; this.changes=changes;
    }

    /**
     * 返回当前主机绑定探针的有限映射。
     * @param hostId 授权主机
     * @param agentId 当前探针
     * @return 已批准映射，空表示尚未允许维度采集
     */
    public List<Registration> registrations(EntityId hostId,EntityId agentId) {
        identities.requireActive(hostId,agentId);
        return mapper.registrations(hostId,agentId);
    }

    /**
     * 验证目录、身份及明确登记，拒绝未知别名。
     * @param hostId 授权主机
     * @param agentId 明确探针
     * @param series 固定指标和维度
     */
    public void requireRegistered(EntityId hostId,EntityId agentId,MetricTypes.Series series) {
        MetricCatalog.validate(series); identities.requireActive(hostId,agentId);
        for (var dimension:series.dimensions().entrySet()) {
            Integer count=mapper.countRegistration(hostId,agentId,dimension.getKey(),dimension.getValue());
            if (count==null || count!=1) throw rejected("METRIC_DIMENSION_NOT_REGISTERED");
        }
    }

    /**
     * 登记不可变映射并预留实际新增系列，同一事务防止多实例超配。
     * @param hostId 当前授权主机
     * @param request 经过边界约束的登记
     * @return 新建或相同内容重放的映射
     */
    public Registration register(EntityId hostId,Register request) {
        validate(request);
        return transactions.execute(status->{
            lockBudget();
            identities.requireActive(hostId,request.agentId());
            List<Registration> existing=registrations(hostId,request.agentId()).stream()
                    .filter(registration->registration.dimension().equals(request.dimension()) && registration.alias().equals(request.alias())).toList();
            if (!existing.isEmpty()) { verifySame(existing.getFirst(),request); return existing.getFirst(); }
            mapper.insertRegistration(hostId,request);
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
    public MetricPointTypes.SeriesKey reserveSeries(EntityId hostId,EntityId agentId,MetricTypes.Series series) {
        MetricPointTypes.SeriesKey canonical=MetricPointIdentity.series(hostId,agentId,series);
        List<String> existing=mapper.seriesLabels(canonical.key());
        if (!existing.isEmpty() && !existing.getFirst().equals(canonical.labels())) throw rejected("METRIC_IDENTITY_COLLISION");
        // 已登记系列不增加基数；新点的未决背压仍由预留入口单独检查。
        if (existing.isEmpty()) {
            Budget budget=budget(hostId,agentId);
            if (budget.perAgentSeries()>=200 || budget.fleetHostSeries()>=2200) throw rejected("METRIC_SERIES_BUDGET_EXCEEDED");
        }
        mapper.reserveSeries(canonical,hostId,agentId,series.metric());
        return canonical;
    }

    /**
     * 读取当前实际系列和未决数量，停止水位为冻结的百分之八十五。
     * @param hostId 授权主机，仅用于身份归属
     * @param agentId 明确探针
     * @return 预算快照
     */
    public Budget budget(EntityId hostId,EntityId agentId) {
        return budgetFrom(mapper.budget(agentId));
    }

    /** 以统一事务锁串行化主机系列与未决预留，避免多实例各自低估配额。 */
    public void lockBudget() {
        mapper.setLockTimeout();
        mapper.lockBudget();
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
     * 保留既有每点保守成本、百分之八十五背压和硬期限积压语义。
     * @param pending 数据库预算投影
     * @return 含固定配额与实际占用的预算
     */
    private static Budget budgetFrom(BudgetRow pending) {
        long pendingBytes=Math.max(pending.bytes(),pending.points()*3355L);
        return new Budget(pending.agentSeries(),200,pending.fleetSeries(),2200,2000,5000,pending.points(),20000,
                pendingBytes,pending.age(),pending.overdue(),pending.points()>=17000 || pendingBytes>=57042534L || pending.overdue());
    }
}
