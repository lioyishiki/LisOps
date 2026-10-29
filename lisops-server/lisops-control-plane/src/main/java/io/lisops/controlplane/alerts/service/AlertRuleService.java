package io.lisops.controlplane.alerts.service;

import io.lisops.contracts.EntityId;
import io.lisops.controlplane.alerts.dto.AlertTypes;
import java.util.List;

/** 定义有限指标规则的授权维护的调用合同，执行与事务由实现承担。 */
public interface AlertRuleService {

    /**
     * 获取当前用户有权读取的规则。
     * @param hostId 可选主机过滤
     * @return 当前范围规则
     * @throws org.springframework.dao.DataAccessException 实时授权、指标登记、规则或变更记录的数据库操作失败
     * @throws io.lisops.foundation.http.ApiException 当前会话、告警读取动作或目标主机授权无效
     * @throws IllegalStateException 持久化规则内容损坏，或规则及变更字段无法编码
     */
    List<AlertTypes.Rule> list(EntityId hostId);

    /**
     * 创建独立触发/恢复配置与持久空窗口。
     * @param request 待创建规则
     * @return 创建后的规则
     * @throws org.springframework.dao.DataAccessException 实时授权、指标登记、规则或变更记录的数据库操作失败
     * @throws io.lisops.foundation.http.ApiException 当前授权无效，或规则阈值、名称、迟滞区间、固定指标序列不合法
     * @throws IllegalStateException 持久化规则内容损坏，或规则及变更字段无法编码
     */
    AlertTypes.Rule create(AlertTypes.RuleRequest request);

    /**
     * 按版本修改配置；series身份固定，避免旧活动告警迁移到另一主机。
     * @param id 规则标识
     * @param request 新配置
     * @return 更新后规则
     * @throws org.springframework.dao.DataAccessException 实时授权、指标登记、规则或变更记录的数据库操作失败
     * @throws io.lisops.foundation.http.ApiException 当前授权无效，或规则不存在、版本冲突、参数非法、固定指标序列发生变化
     * @throws IllegalStateException 持久化规则内容损坏，或规则及变更字段无法编码
     */
    AlertTypes.Rule update(EntityId id,AlertTypes.RuleRequest request);

    /**
     * 删除规则只停止评估，不伪造恢复事件。
     * @param id 规则标识
     * @param version 当前版本
     * @throws org.springframework.dao.DataAccessException 实时授权、指标登记、规则或变更记录的数据库操作失败
     * @throws io.lisops.foundation.http.ApiException 当前授权无效，或规则不存在、已删除、版本冲突
     * @throws IllegalStateException 持久化规则内容损坏，或规则及变更字段无法编码
     */
    void delete(EntityId id,long version);
}
