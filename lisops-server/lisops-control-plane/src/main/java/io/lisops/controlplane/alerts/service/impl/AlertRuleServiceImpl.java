package io.lisops.controlplane.alerts.service.impl;

import io.lisops.contracts.EntityId;
import io.lisops.controlplane.alerts.dto.AlertTypes;
import io.lisops.controlplane.alerts.repository.AlertRuleRepository;
import io.lisops.controlplane.alerts.service.AlertRuleService;
import io.lisops.controlplane.audit.service.HostOperationChangeWriter;
import io.lisops.controlplane.identity.service.SecurityAccess;
import io.lisops.controlplane.metrics.service.MetricQueryService;
import io.lisops.foundation.http.ApiException;
import io.lisops.foundation.metrics.MetricTypes;
import java.util.List;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 在动作/主机权限和series登记约束内维护阈值规则及真实变更记录。 */
@Service("alertRuleService")
public class AlertRuleServiceImpl implements AlertRuleService {
    private final AlertRuleRepository rules;
    private final SecurityAccess access;
    private final MetricQueryService metrics;
    private final HostOperationChangeWriter changes;
    /**
     * 注入规则、授权、series校验和事务变更记录。
     * @param rules 规则仓储
     * @param access 实时权限
     * @param metrics 指标目录与登记检查
     * @param changes 业务事务变更记录
     */
    public AlertRuleServiceImpl(AlertRuleRepository rules,SecurityAccess access,MetricQueryService metrics,HostOperationChangeWriter changes) {
        this.rules=rules; this.access=access; this.metrics=metrics; this.changes=changes;
    }
    /**
     * 获取当前用户有权读取的规则。
     * @param hostId 可选主机过滤
     * @return 当前范围规则
     * @throws org.springframework.dao.DataAccessException 实时授权、指标登记、规则或变更记录的数据库操作失败
     * @throws io.lisops.foundation.http.ApiException 当前会话、告警读取动作或目标主机授权无效
     * @throws IllegalStateException 持久化规则内容损坏，或规则及变更字段无法编码
     */
    @Transactional(readOnly=true)
    public List<AlertTypes.Rule> list(EntityId hostId) {
        access.requireAction("alert:read");
        if (hostId!=null) { access.requireHost(hostId); return rules.list(Set.of(hostId)); }
        return rules.list(access.visibleHostIds());
    }
    /**
     * 创建独立触发/恢复配置与持久空窗口。
     * @param request 待创建规则
     * @return 创建后的规则
     * @throws org.springframework.dao.DataAccessException 实时授权、指标登记、规则或变更记录的数据库操作失败
     * @throws io.lisops.foundation.http.ApiException 当前授权无效，或规则阈值、名称、迟滞区间、固定指标序列不合法
     * @throws IllegalStateException 持久化规则内容损坏，或规则及变更字段无法编码
     */
    @Transactional
    public AlertTypes.Rule create(AlertTypes.RuleRequest request) {
        validate(request); EntityId id=rules.newIdentity(); rules.insert(id,request);
        changes.record(request.hostId(),"alert-rule:create",id,java.util.Map.of("ruleId",id.toString()));
        return rules.find(id);
    }
    /**
     * 按版本修改配置；series身份固定，避免旧活动告警迁移到另一主机。
     * @param id 规则标识
     * @param request 新配置
     * @return 更新后规则
     * @throws org.springframework.dao.DataAccessException 实时授权、指标登记、规则或变更记录的数据库操作失败
     * @throws io.lisops.foundation.http.ApiException 当前授权无效，或规则不存在、版本冲突、参数非法、固定指标序列发生变化
     * @throws IllegalStateException 持久化规则内容损坏，或规则及变更字段无法编码
     */
    @Transactional
    public AlertTypes.Rule update(EntityId id,AlertTypes.RuleRequest request) {
        validate(request); var current=rules.find(id).configuration(); access.requireHost(current.hostId());
        if (!current.hostId().equals(request.hostId()) || !current.agentId().equals(request.agentId())
                || !current.metric().equals(request.metric()) || !current.dimensions().equals(request.dimensions())) throw invalid();
        rules.update(id,request);
        changes.record(request.hostId(),"alert-rule:update",id,java.util.Map.of("ruleId",id.toString(),"version",request.version()+1));
        return rules.find(id);
    }
    /**
     * 删除规则只停止评估，不伪造恢复事件。
     * @param id 规则标识
     * @param version 当前版本
     * @throws org.springframework.dao.DataAccessException 实时授权、指标登记、规则或变更记录的数据库操作失败
     * @throws io.lisops.foundation.http.ApiException 当前授权无效，或规则不存在、已删除、版本冲突
     * @throws IllegalStateException 持久化规则内容损坏，或规则及变更字段无法编码
     */
    @Transactional
    public void delete(EntityId id,long version) {
        access.requireAction("alert:write"); var rule=rules.find(id); access.requireHost(rule.configuration().hostId());
        rules.delete(id,version); changes.record(rule.configuration().hostId(),"alert-rule:delete",id,java.util.Map.of("ruleId",id.toString()));
    }
    /**
     * 在访问VM前校验权限、数值、有限series和不相交的迟滞区间。
     * @param request 外部配置
     * @throws org.springframework.dao.DataAccessException 实时授权、指标登记、规则或变更记录的数据库操作失败
     * @throws io.lisops.foundation.http.ApiException 当前授权无效，或规则阈值、名称、迟滞区间、固定指标序列不合法
     */
    private void validate(AlertTypes.RuleRequest request) {
        access.requireAction("alert:write"); access.requireHost(request.hostId());
        if (!Double.isFinite(request.triggerThreshold()) || !Double.isFinite(request.recoveryThreshold())
                || request.name().isBlank() || request.name().codePointCount(0,request.name().length())>128) throw invalid();
        boolean high=request.triggerOperator()==AlertTypes.Operator.GT || request.triggerOperator()==AlertTypes.Operator.GTE;
        boolean recoveryHigh=request.recoveryOperator()==AlertTypes.Operator.GT || request.recoveryOperator()==AlertTypes.Operator.GTE;
        if (high==recoveryHigh || high && request.recoveryThreshold()>=request.triggerThreshold()
                || !high && request.recoveryThreshold()<=request.triggerThreshold()) throw invalid();
        metrics.validateSeries(request.hostId(),request.agentId(),new MetricTypes.Series(request.metric(),request.dimensions()));
    }
    /**
     * 构造规则阈值或固定指标序列的参数错误。
     * @return 固定的无效规则异常
     */
    private static ApiException invalid() { return new ApiException("ALERT_RULE_INVALID","规则阈值或固定series不合法",HttpStatus.BAD_REQUEST); }
}
