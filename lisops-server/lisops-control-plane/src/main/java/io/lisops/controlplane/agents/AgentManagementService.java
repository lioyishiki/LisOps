package io.lisops.controlplane.agents;

import io.lisops.controlplane.audit.AuditWriter;
import io.lisops.controlplane.identity.SecurityAccess;
import io.lisops.foundation.http.ApiException;
import io.lisops.foundation.security.SecuritySecrets;
import java.time.Clock;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 在主机授权范围内管理探针名称、凭据生命周期和查询状态。 */
@Service
public class AgentManagementService {
    private final AgentRepository agents;
    private final AgentPresenceService presence;
    private final SecurityAccess access;
    private final AuditWriter audit;
    private final Clock clock;
    // 每次身份变更都必须伴随主机授权与审计；若用例拆分，再调整这些依赖的组合。
    /** 注入主机授权、在线状态、身份存储、审计和时钟，统一身份变更边界。 */
    public AgentManagementService(AgentRepository agents,AgentPresenceService presence,SecurityAccess access,AuditWriter audit,Clock clock) {
        this.agents=agents; this.presence=presence; this.access=access; this.audit=audit; this.clock=clock;
    }
    /** 核对读取动作并归并失效在线记录，再按主机授权范围分页。 */
    @Transactional
    public AgentTypes.Page page(AgentRepository.Filter filter) {
        access.requireAction("host:read"); presence.reconcile();
        return agents.page(filter,access.visibleHostIds());
    }
    /** 核对探针所属主机权限并刷新在线判定，返回最新公开状态。 */
    @Transactional
    public AgentTypes.Agent find(UUID id) {
        access.requireAction("host:read");
        var agent=agents.find(id); access.requireHost(agent.hostId()); presence.reconcile();
        return agents.find(id);
    }
    /** 在事务中校验主机权限和码点长度，保存名称并记录审计。 */
    @Transactional
    public AgentTypes.Agent rename(UUID id,AgentTypes.Rename request) {
        access.requireAction("host:write"); requireHost(id);
        AgentText.requireBounded(request.name(),128);
        agents.rename(id,request.name());
        audit.event(actor(),"agent:rename",id.toString(),"SUCCESS");
        return agents.find(id);
    }
    /** 锁定当前身份并替换摘要和凭据版本，让旧连接失效且仅返回一次新明文。 */
    @Transactional
    public AgentTypes.Identity rotate(UUID id) {
        access.requireAction("credential:issue"); requireHost(id);
        var identity=agents.secret(id);
        if (identity.agent().revokedAt()!=null || !identity.generation().equals(access.current().recoveryGeneration())) throw revoked();
        String secret=SecuritySecrets.randomToken(); agents.rotate(id,SecuritySecrets.sha256(secret));
        presence.identityChanged(identity,"OFFLINE","CREDENTIAL_ROTATED",clock.instant());
        audit.event(actor(),"agent:credential-rotate",id.toString(),"SUCCESS");
        return AgentCredentialService.identity(id,identity.generation(),secret);
    }
    /** 幂等撤销探针身份，首次变更同时记录状态事件与审计。 */
    @Transactional
    public AgentTypes.Agent revoke(UUID id) {
        access.requireAction("credential:revoke"); requireHost(id);
        var identity=agents.secret(id);
        if (identity.agent().revokedAt()==null) {
            agents.revoke(id,clock.instant());
            presence.identityChanged(identity,"REVOKED","CREDENTIAL_REVOKED",clock.instant());
            audit.event(actor(),"agent:credential-revoke",id.toString(),"SUCCESS");
        }
        return agents.find(id);
    }
    /** 从探针记录取得主机标识后执行资源范围校验。 */
    private void requireHost(UUID id) { access.requireHost(agents.find(id).hostId()); }
    /** 取得当前已认证用户标识，作为业务审计主体。 */
    private String actor() { return access.current().userId().toString(); }
    /** 拒绝对撤销或旧恢复代际的身份继续轮换凭据。 */
    private static ApiException revoked() { return new ApiException("AGENT_REVOKED","探针身份已失效，需要重新注册",HttpStatus.CONFLICT); }
}
