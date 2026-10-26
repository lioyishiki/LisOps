package io.lisops.controlplane.identity;

import io.lisops.foundation.http.ApiException;
import io.lisops.foundation.security.BrowserSessions;
import io.lisops.foundation.security.TrustedRecovery;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Collection;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/** 每次请求重读数据库权威，分别校验动作权限与主机资源授权。 */
@Component
public class SecurityAccess {
    private final BrowserSessions sessions;
    private final IdentityRepository identities;
    private final TrustedRecovery recovery;
    private final AccessAudit accessAudit;
    private final java.time.Clock clock;

    // 时钟属于认证权威输入；若其他请求角色也使用，再调整依赖组合。
    /** 注入会话、数据库、恢复、拒绝审计与时钟，构建每次请求的实时认证权威。 */
    public SecurityAccess(BrowserSessions sessions, IdentityRepository identities, TrustedRecovery recovery, AccessAudit accessAudit, java.time.Clock clock) {
        this.sessions = sessions; this.identities = identities; this.recovery = recovery; this.accessAudit = accessAudit;
        this.clock = clock;
    }
    /** 承载经过当前请求权威验证的用户身份、权限和恢复代际。 */
    public record Principal(UUID userId, String username, Set<String> permissions, String recoveryGeneration) {}

    /** 核对恢复权威、Redis 会话及数据库账户和会话记录，再实时读取动作权限。 */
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
    /** 取得本请求已认证的用户标识，防止身份变更后丢失审计主体。 */
    UUID auditActor() {
        Object actor = request().getAttribute("lisops.auditActor");
        if (!(actor instanceof UUID id)) throw new IllegalStateException("Audit requires an authenticated request actor");
        return id;
    }
    /** 要求动作同时属于平台白名单与当前用户权限集合。 */
    public void requireAction(String action) {
        Principal principal = current();
        if (!IdentityActions.ALL.contains(action) || !principal.permissions().contains(action)) denied(principal, action, "action");
    }
    /** 以统一批量资源检查校验单个主机授权。 */
    public void requireHost(UUID hostId) { requireHosts(Set.of(hostId)); }
    /** 完整检查目标主机集合，任一越权都拒绝整批请求。 */
    public void requireHosts(Collection<UUID> hostIds) {
        Principal principal = current();
        Set<UUID> allowed = identities.visibleHosts(principal.userId(), principal.recoveryGeneration());
        for (UUID hostId : hostIds) if (!allowed.contains(hostId)) denied(principal, "host:access", hostId.toString());
    }
    /** 返回当前认证主体在当前恢复代际中的显式主机授权集合。 */
    public Set<UUID> visibleHostIds() {
        Principal principal = current();
        return Set.copyOf(identities.visibleHosts(principal.userId(), principal.recoveryGeneration()));
    }
    /** 先独立记录权限拒绝审计，再抛出统一禁止访问错误。 */
    private void denied(Principal principal, String action, String target) {
        accessAudit.denied(principal.userId(), action, target);
        throw new ApiException("FORBIDDEN", "权限不足", HttpStatus.FORBIDDEN);
    }
    /** 读取当前线程绑定的 Servlet 请求，用于会话与审计主体关联。 */
    private static HttpServletRequest request() {
        return ((org.springframework.web.context.request.ServletRequestAttributes)
                org.springframework.web.context.request.RequestContextHolder.currentRequestAttributes()).getRequest();
    }
}
