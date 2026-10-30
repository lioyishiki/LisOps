package io.lisops.controlplane.audit.repository;

import io.lisops.contracts.EntityId;
import io.lisops.controlplane.audit.dto.AuditEvent;
import io.lisops.controlplane.audit.dto.AuditEventInsert;
import io.lisops.controlplane.audit.dto.AuditQuery;
import io.lisops.controlplane.audit.dto.AuditSearch;
import io.lisops.controlplane.audit.dto.HostOperationChangeInsert;
import io.lisops.controlplane.audit.mapper.AuditMapper;
import java.util.List;
import org.springframework.stereotype.Repository;

/** 保存安全审计与真实变更事实；事务传播和公开投影仍由原用例控制。 */
@Repository
public class AuditRepository {
    private final AuditMapper mapper;
    /**
     * 绑定真实审计 SQL 映射。
     * @param mapper 当前事务中的 MyBatis 代理
     */
    public AuditRepository(AuditMapper mapper) { this.mapper=mapper; }
    /**
     * 保存已经规范编码和计算哈希的审计事件。
     * @param event 完整持久化审计字段
     */
    public void insert(AuditEventInsert event) { mapper.insert(event); }
    /**
     * 读取原过滤范围的总数，调用方先计数后读取页。
     * @param query 验证后的分页与过滤
     * @return 同一数据库快照中的总数
     */
    public long count(AuditQuery query) { return mapper.count(search(query)); }
    /**
     * 读取只含公开字段的当前页。
     * @param query 验证后的分页与过滤
     * @return 按原时刻及标识排序的事件
     */
    public List<AuditEvent> page(AuditQuery query) { return mapper.page(search(query)); }
    /**
     * 保存调用方已验证的成功变更。
     * @param change 真实业务变更及允许字段
     */
    public void insertChange(HostOperationChangeInsert change) { mapper.insertChange(change); }
    /**
     * 保存目标确实存在的拒绝或失败事实。
     * @param change 当前已认证请求的固定失败事实
     */
    public void insertFailure(HostOperationChangeInsert change) { mapper.insertFailure(change); }
    /**
     * 从规则权威读取实际目标主机，不采用失败请求自报主机。
     * @param ruleId 当前规则标识
     * @return 实际目标；未知规则为空列表
     */
    public List<EntityId> ruleHosts(EntityId ruleId) { return mapper.ruleHosts(ruleId); }
    /**
     * 主体列原本为文本，保留字符串绑定和原整数页偏移。
     * @param query 已验证的查询合同
     * @return 与 SQL 参数顺序一致的规范查询参数
     */
    private static AuditSearch search(AuditQuery query) {
        return new AuditSearch(query,query.actorId()==null?null:query.actorId().toString(),(query.page()-1)*query.size());
    }
}
