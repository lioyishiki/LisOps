package io.lisops.controlplane.audit.service;

import io.lisops.controlplane.audit.dto.AuditQuery;
import io.lisops.controlplane.audit.dto.AuditTypes.Page;

/** 定义审计字段白名单投影与一致快照分页的调用合同，执行与事务由实现承担。 */
public interface AuditQueryService {

    /**
     * 在可重复读快照中查询总数与当前页，只选择公开审计字段。
     *
     * @param query 已验证分页边界和格式的审计过滤条件
     * @return 当前页审计公开事件、过滤总数和请求分页边界
     */
    Page list(AuditQuery query);
}
