package io.lisops.controlplane.identity.service.impl;

import io.lisops.contracts.EntityId;
import io.lisops.controlplane.identity.repository.IdentityRepository;
import io.lisops.controlplane.identity.service.BackgroundAuthorization;
import io.lisops.foundation.http.ApiException;
import io.lisops.foundation.security.TrustedRecovery;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/** 使用既有账户和授权权威进行每次后台派发前检查。 */
@Service
public class BackgroundAuthorizationImpl implements BackgroundAuthorization {
    private final IdentityRepository identities;
    private final TrustedRecovery recovery;
    /**
     * 注入权威状态。
     * @param identities 账户与主机权限
     * @param recovery 外部恢复权威
     */
    public BackgroundAuthorizationImpl(IdentityRepository identities, TrustedRecovery recovery) {
        this.identities = identities; this.recovery = recovery;
    }
    /** 重新读取真实账户、创建动作及主机授权，不伪造 HTTP 请求身份。 {@inheritDoc} */
    @Override public void requireTaskOwner(EntityId owner, Set<EntityId> hosts, String generation) {
        require(owner,hosts,generation,"task:create");
    }
    /** 重新读取真实审批权限和主机授权，历史审批不替代当前权限。 {@inheritDoc} */
    @Override public void requireTaskApprover(EntityId approver,Set<EntityId> hosts,String generation) {
        require(approver,hosts,generation,"task:approve");
    }
    /** 后台同一授权事实只保留一个实现。 */
    private void require(EntityId owner,Set<EntityId> hosts,String generation,String action) {
        var account = identities.account(owner);
        if (!recovery.current().generation().equals(generation) || account == null || !account.enabled()
                || !generation.equals(account.generation()) || !identities.permissions(owner).contains(action)
                || !identities.visibleHosts(owner,generation).containsAll(hosts))
            throw new ApiException("TASK_OWNER_FORBIDDEN", "任务授权主体的当前权限已失效", HttpStatus.FORBIDDEN);
    }
}
