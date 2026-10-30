package io.lisops.controlplane.audit.service.impl;

import io.lisops.controlplane.audit.dto.AuditEvent;
import io.lisops.controlplane.audit.dto.AuditQuery;
import io.lisops.controlplane.audit.dto.AuditTypes.Page;
import io.lisops.controlplane.audit.repository.AuditRepository;
import io.lisops.controlplane.audit.service.AuditQueryService;
import java.util.List;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** 在同一数据库快照中查询审计总数与经过白名单投影的分页事件。 */
@Service("auditQueryService")
public class AuditQueryServiceImpl implements AuditQueryService {
    private final AuditRepository repository;

    /**
     * 注入只用于审计读取的真实仓储。
     *
     * @param repository 参与当前业务事务的审计仓储
     */
    public AuditQueryServiceImpl(AuditRepository repository) {
        this.repository = repository;
    }

    /**
     * 在可重复读快照中查询总数与当前页，只选择公开审计字段。
     *
     * @param query 已验证分页边界和格式的审计过滤条件
     * @return 当前页审计公开事件、过滤总数和请求分页边界
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Page list(AuditQuery query) {
        long total=repository.count(query);
        List<AuditEvent> events=repository.page(query);
        return new Page(events, total, query.page(), query.size());
    }

}
