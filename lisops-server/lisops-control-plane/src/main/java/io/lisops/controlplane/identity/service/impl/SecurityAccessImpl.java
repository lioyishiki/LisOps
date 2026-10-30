package io.lisops.controlplane.identity.service.impl;

import io.lisops.contracts.EntityId;
import io.lisops.controlplane.identity.dto.IdentityDtos.Principal;
import io.lisops.controlplane.identity.repository.IdentityRepository;
import io.lisops.controlplane.identity.service.SecurityAccess;
import io.lisops.controlplane.identity.validation.IdentityActions;
import io.lisops.foundation.http.ApiException;
import io.lisops.foundation.security.BrowserSessions;
import io.lisops.foundation.security.TrustedRecovery;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Collection;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/** 每次请求重读数据库权威，分别校验动作权限与主机资源授权。 */
@Component("securityAccess")
public class SecurityAccessImpl implements SecurityAccess {
    private final BrowserSessions sessions;
    private final IdentityRepository identities;
    private final TrustedRecovery recovery;
    private final AccessAudit accessAudit;
    private final java.time.Clock clock;

    // 时钟属于认证权威输入；若其他请求角色也使用，再调整依赖组合。
    /**
     * 注入会话、数据库、恢复、拒绝审计与时钟，构建每次请求的实时认证权威。
     *
     * @param sessions 处理 Redis 会话、Cookie 和 CSRF 校验的组件
     * @param identities 实时读取账户、会话及权限权威的仓储
     * @param recovery 提供已验证签名清单与当前代际的恢复权威
     * @param accessAudit 使用独立事务记录权限拒绝的审计组件
     * @param clock 统一提供当前时刻的可替换时钟
     */
    public SecurityAccessImpl(BrowserSessions sessions, IdentityRepository identities, TrustedRecovery recovery, AccessAudit accessAudit, java.time.Clock clock) {
        this.sessions = sessions; this.identities = identities; this.recovery = recovery; this.accessAudit = accessAudit;
        this.clock = clock;
    }

    /**
     * 核对恢复权威、Redis 会话及数据库账户和会话记录，再实时读取动作权限。
     *
     * @return 经过恢复、Redis 及数据库权威重新核验的当前用户主体
     * @throws ApiException 当前请求缺少可重新核验的有效会话身份
     */
    public Principal current() {
        var current = recovery.current();
        var subject = sessions.subject(sessions.token(request()));
        if (!subject.generation().equals(current.generation())) throw BrowserSessions.anonymous();
        var account = identities.account(subject.userId());
        if (account == null || !account.enabled() || !account.generation().equals(current.generation())
                || account.authenticationVersion() != subject.authenticationVersion()) throw BrowserSessions.anonymous();
        if (!identities.sessionActive(subject, clock.instant())) throw BrowserSessions.anonymous();
        request().setAttribute("lisops.auditActor", account.id());
        return new Principal(account.id(), account.username(), Set.copyOf(identities.permissions(account.id())), current.generation());
    }
    /**
     * 取得本请求已认证的用户标识，防止身份变更后丢失审计主体。
     *
     * @return 本请求先前已通过权威认证的用户 实体 ID
     * @throws IllegalStateException 当前请求尚未记录经过认证的审计主体
     */
    public EntityId auditActor() {
        Object actor = request().getAttribute("lisops.auditActor");
        if (!(actor instanceof EntityId id)) throw new IllegalStateException("Audit requires an authenticated request actor");
        return id;
    }
    /**
     * 要求动作同时属于平台白名单与当前用户权限集合。
     *
     * @param action 需要校验或记录的固定动作权限标识
     */
    public void requireAction(String action) {
        Principal principal = current();
        if (!IdentityActions.ALL.contains(action) || !principal.permissions().contains(action)) denied(principal, action, "action");
    }
    /**
     * 以统一批量资源检查校验单个主机授权。
     *
     * @param hostId 目标主机资产的唯一标识
     */
    public void requireHost(EntityId hostId) { requireHosts(Set.of(hostId)); }
    /**
     * 完整检查目标主机集合，任一越权都拒绝整批请求。
     *
     * @param hostIds 本次操作必须完整验证的主机标识集合
     */
    public void requireHosts(Collection<EntityId> hostIds) {
        Principal principal = current();
        Set<EntityId> allowed = identities.visibleHosts(principal.userId(), principal.recoveryGeneration());
        for (EntityId hostId : hostIds) if (!allowed.contains(hostId)) denied(principal, "host:access", hostId.toString());
    }
    /**
     * 返回当前认证主体在当前恢复代际中的显式主机授权集合。
     *
     * @return 当前用户在当前恢复代际被显式授权的有效主机标识集合；没有授权时为空集合
     */
    public Set<EntityId> visibleHostIds() {
        Principal principal = current();
        return Set.copyOf(identities.visibleHosts(principal.userId(), principal.recoveryGeneration()));
    }
    /**
     * 先独立记录权限拒绝审计，再抛出统一禁止访问错误。
     *
     * @param principal 已通过权威校验且需要审计其访问的当前用户主体
     * @param action 需要校验或记录的固定动作权限标识
     * @param target 审计目标的固定资源标识，不包含任意业务文本
     * @throws ApiException 当前用户没有对应动作或目标主机的显式授权
     */
    private void denied(Principal principal, String action, String target) {
        accessAudit.denied(principal.userId(), action, target);
        throw new ApiException("FORBIDDEN", "权限不足", HttpStatus.FORBIDDEN);
    }
    /**
     * 读取当前线程绑定的 Servlet 请求，用于会话与审计主体关联。
     *
     * @return 当前线程绑定的 Servlet 请求
     */
    private static HttpServletRequest request() {
        return ((org.springframework.web.context.request.ServletRequestAttributes)
                org.springframework.web.context.request.RequestContextHolder.currentRequestAttributes()).getRequest();
    }
}
