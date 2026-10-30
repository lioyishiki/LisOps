package io.lisops.controlplane.registration.service.impl;

import io.lisops.contracts.EntityId;
import io.lisops.controlplane.audit.service.AuditWriter;
import io.lisops.controlplane.identity.service.SecurityAccess;
import io.lisops.controlplane.registration.dto.CredentialMetadata;
import io.lisops.controlplane.registration.dto.RegistrationTypes;
import io.lisops.controlplane.registration.repository.RegistrationCredentialRepository;
import io.lisops.controlplane.registration.service.RegistrationCredentialService;
import io.lisops.foundation.http.ApiException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** 在主机授权范围内维护注册凭证查询、过期标记和撤销状态。 */
@Service("registrationCredentialService")
public class RegistrationCredentialServiceImpl implements RegistrationCredentialService {
    private final RegistrationCredentialRepository credentials;
    private final SecurityAccess access;
    private final AuditWriter audit;

    /**
     * 注入凭证存储、实时权限和审计，协调查询与撤销事务。
     *
     * @param credentials 保存一次性凭证摘要与主机绑定的仓储
     * @param access 逐请求读取权威状态的动作与主机资源授权组件
     * @param audit 写入固定标识符事件的事务审计服务
     */
    public RegistrationCredentialServiceImpl(RegistrationCredentialRepository credentials, SecurityAccess access, AuditWriter audit) {
        this.credentials = credentials;
        this.access = access;
        this.audit = audit;
    }

    /**
     * 验证主机授权和分页边界，归并过期状态后以可重复读事务查询分页。
     *
     * @param hostId 目标主机资产的唯一标识
     * @param page 从 1 开始的请求页码
     * @param size 每页记录数，业务查询上限为 100
     * @return 指定主机的不含秘密凭证元数据当前页与总数
     * @throws ApiException 页码或每页数量超出注册凭证查询允许范围
     */
    @Transactional(isolation = Isolation.REPEATABLE_READ)
    public RegistrationTypes.CredentialPage list(EntityId hostId, int page, int size) {
        authorize(hostId, "credential:read");
        if (page < 1 || page > 100000 || size < 1 || size > 100) {
            throw new ApiException("INVALID_ARGUMENT", "分页参数不符合约束", HttpStatus.BAD_REQUEST);
        }
        credentials.expire(hostId);
        return credentials.list(hostId, page, size);
    }

    /**
     * 验证主机范围并归并过期状态，再返回凭证元数据。
     *
     * @param hostId 目标主机资产的唯一标识
     * @param id 目标一次性注册凭证标识
     * @return 不含凭据秘密和摘要的生命周期元数据
     */
    @Transactional
    public CredentialMetadata detail(EntityId hostId, EntityId id) {
        authorize(hostId, "credential:read");
        credentials.expire(hostId);
        return credentials.metadata(id, hostId);
    }

    /**
     * 幂等处理已撤销凭证，只允许已签发状态转换，首次成功转换才记录审计。
     *
     * @param hostId 目标主机资产的唯一标识
     * @param id 目标一次性注册凭证标识
     * @return 不含凭据秘密和摘要的生命周期元数据
     * @throws ApiException 凭证已经不能撤销，或并发变化使本次撤销未生效
     */
    @Transactional
    public CredentialMetadata revoke(EntityId hostId, EntityId id) {
        authorize(hostId, "credential:revoke");
        credentials.expire(hostId);
        CredentialMetadata before = credentials.metadata(id, hostId);
        if ("REVOKED".equals(before.status())) return before;
        if (!"ISSUED".equals(before.status())) throw conflict();
        boolean changed = credentials.revoke(id, hostId);
        CredentialMetadata after = credentials.metadata(id, hostId);
        if (!"REVOKED".equals(after.status())) throw conflict();
        if (changed) audit.event(access.current().userId().toString(), "credential:revoke", id.toString(), "SUCCESS");
        return after;
    }

    /**
     * 同时验证动作、有效主机和资源授权，避免仅凭动作权限访问其他主机凭证。
     *
     * @param hostId 目标主机资产的唯一标识
     * @param action 需要校验或记录的固定动作权限标识
     */
    private void authorize(EntityId hostId, String action) {
        access.requireAction(action);
        credentials.requireActiveHost(hostId);
        access.requireHost(hostId);
    }

    /**
     * 对已消费、已过期或发生并发变化的不可撤销凭证返回状态冲突。
     *
     * @return 错误码为 {@code CREDENTIAL_STATE_CONFLICT} 的业务异常对象，由调用方决定何时抛出
     */
    private static ApiException conflict() {
        return new ApiException("CREDENTIAL_STATE_CONFLICT", "注册凭证状态不允许撤销", HttpStatus.CONFLICT);
    }
}
