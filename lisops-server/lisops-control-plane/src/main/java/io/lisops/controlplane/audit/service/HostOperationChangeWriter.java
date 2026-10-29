package io.lisops.controlplane.audit.service;

import io.lisops.contracts.EntityId;
import io.lisops.controlplane.audit.dto.AuditTypes.FailedChange;
import java.util.Map;

/** 定义真实主机变更审计的调用合同，具体执行与事务由实现承担。 */
public interface HostOperationChangeWriter {

    /**
     * 记录来自真实主机/规则写入用例的成功变更；禁止外部直接提交任意记录。
     * @param hostId 授权主机
     * @param action 固定业务动作
     * @param target 实际修改对象
     * @param safeFields 允许的标识/版本字段
     * @throws IllegalArgumentException 业务动作、允许字段名或字段内容不符合固定标识符白名单
     * @throws io.lisops.foundation.http.ApiException 当前请求无法重新核验出可信操作者身份
     * @throws org.springframework.dao.DataAccessException 真实主机变更或同事务成功审计的数据库写入失败
     * @throws IllegalStateException 允许字段无法编码为 JSON
     * @throws org.springframework.transaction.IllegalTransactionStateException 通过事务代理调用时没有可加入的既有业务事务
     */
    void record(EntityId hostId,String action,EntityId target,Map<String,Object> safeFields);

    /**
     * 请求失败后仍保留真实主体和目标，独立事务不能被已回滚业务抹除。
     * @param change 已认证请求的失败事实，不含请求原文
     * @throws IllegalArgumentException 失败动作或结果不属于批准的固定值
     * @throws org.springframework.dao.DataAccessException 真实主机变更或同事务成功审计的数据库写入失败
     */
    void failed(FailedChange change);
}
