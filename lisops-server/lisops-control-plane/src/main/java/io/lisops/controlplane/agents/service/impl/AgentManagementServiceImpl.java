package io.lisops.controlplane.agents.service.impl;

import io.lisops.contracts.EntityId;
import io.lisops.controlplane.agents.dto.AgentTypes;
import io.lisops.controlplane.agents.repository.AgentRepository;
import io.lisops.controlplane.agents.service.AgentManagementService;
import io.lisops.controlplane.agents.service.AgentPresenceService;
import io.lisops.controlplane.agents.validation.AgentText;
import io.lisops.controlplane.audit.service.AuditWriter;
import io.lisops.controlplane.identity.service.SecurityAccess;
import io.lisops.foundation.http.ApiException;
import io.lisops.foundation.security.SecuritySecrets;
import java.time.Clock;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 在主机授权范围内管理探针名称、凭据生命周期和查询状态。 */
@Service("agentManagementService")
public class AgentManagementServiceImpl implements AgentManagementService {
    private final AgentRepository agents;
    private final AgentPresenceService presence;
    private final SecurityAccess access;
    private final AuditWriter audit;
    private final Clock clock;
    // 每次身份变更都必须伴随主机授权与审计；若用例拆分，再调整这些依赖的组合。
    /**
     * 注入主机授权、在线状态、身份存储、审计和时钟，统一身份变更边界。
     *
     * @param agents 持久化探针身份、凭据摘要和连接状态的仓储
     * @param presence 基于服务端心跳与路由权威维护在线状态的服务
     * @param access 逐请求读取权威状态的动作与主机资源授权组件
     * @param audit 写入固定标识符事件的事务审计服务
     * @param clock 统一提供当前时刻的可替换时钟
     */
    public AgentManagementServiceImpl(AgentRepository agents,AgentPresenceService presence,SecurityAccess access,AuditWriter audit,Clock clock) {
        this.agents=agents; this.presence=presence; this.access=access; this.audit=audit; this.clock=clock;
    }
    /**
     * 核对读取动作并归并失效在线记录，再按主机授权范围分页。
     *
     * @param filter 已校验页码、数量、状态和排序的探针过滤条件
     * @return 当前用户可见探针的当前页、过滤总数与分页边界
     */
    @Transactional
    public AgentTypes.Page page(AgentTypes.Filter filter) {
        access.requireAction("host:read"); presence.reconcile();
        return agents.page(filter,access.visibleHostIds());
    }
    /**
     * 核对探针所属主机权限并刷新在线判定，返回最新公开状态。
     *
     * @param id 目标探针的唯一标识
     * @return 不含凭据秘密的当前探针资料及平台在线状态
     */
    @Transactional
    public AgentTypes.Agent find(EntityId id) {
        access.requireAction("host:read");
        var agent=agents.find(id); access.requireHost(agent.hostId()); presence.reconcile();
        return agents.find(id);
    }
    /**
     * 在事务中校验主机权限和码点长度，保存名称并记录审计。
     *
     * @param id 目标探针的唯一标识
     * @param request 探针名称变更请求，名称按码点校验
     * @return 不含凭据秘密的当前探针资料及平台在线状态
     */
    @Transactional
    public AgentTypes.Agent rename(EntityId id,AgentTypes.Rename request) {
        access.requireAction("host:write"); requireHost(id);
        AgentText.requireBounded(request.name(),128);
        agents.rename(id,request.name());
        audit.event(actor(),"agent:rename",id.toString(),"SUCCESS");
        return agents.find(id);
    }
    /**
     * 锁定当前身份并替换摘要和凭据版本，让旧连接失效且仅返回一次新明文。
     *
     * @param id 目标探针的唯一标识
     * @return 包含本次新凭据明文的身份响应，调用方应安全保存且不得记录日志
     * @throws ApiException 探针已撤销或不属于当前恢复代际
     */
    @Transactional
    public AgentTypes.Identity rotate(EntityId id) {
        access.requireAction("credential:issue"); requireHost(id);
        var identity=agents.secret(id);
        if (identity.agent().revokedAt()!=null || !identity.generation().equals(access.current().recoveryGeneration())) throw revoked();
        String secret=SecuritySecrets.randomToken(); agents.rotate(id,SecuritySecrets.sha256(secret));
        presence.identityChanged(change(identity,"OFFLINE","CREDENTIAL_ROTATED"));
        audit.event(actor(),"agent:credential-rotate",id.toString(),"SUCCESS");
        return AgentCredentialServiceImpl.identity(id,identity.generation(),secret);
    }
    /**
     * 幂等撤销探针身份，首次变更同时记录状态事件与审计。
     *
     * @param id 目标探针的唯一标识
     * @return 不含凭据秘密的当前探针资料及平台在线状态
     */
    @Transactional
    public AgentTypes.Agent revoke(EntityId id) {
        access.requireAction("credential:revoke"); requireHost(id);
        var identity=agents.secret(id);
        if (identity.agent().revokedAt()==null) {
            agents.revoke(id,clock.instant());
            presence.identityChanged(change(identity,"REVOKED","CREDENTIAL_REVOKED"));
            audit.event(actor(),"agent:credential-revoke",id.toString(),"SUCCESS");
        }
        return agents.find(id);
    }
    /**
     * 从探针记录取得主机标识后执行资源范围校验。
     *
     * @param id 目标探针的唯一标识
     */
    private void requireHost(EntityId id) { access.requireHost(agents.find(id).hostId()); }
    /**
     * 取得当前已认证用户标识，作为业务审计主体。
     *
     * @return 当前已认证请求用户雪花 ID 的十进制文本形式
     */
    private String actor() { return access.current().userId().toString(); }
    /**
     * 拒绝对撤销或旧恢复代际的身份继续轮换凭据。
     *
     * @return 错误码为 {@code AGENT_REVOKED} 的业务异常对象，由调用方决定何时抛出
     */
    private static ApiException revoked() { return new ApiException("AGENT_REVOKED","探针身份已失效，需要重新注册",HttpStatus.CONFLICT); }
    /**
     * 从内部快照提取事件所需字段，保持凭据摘要只在仓储与业务实现之间流转。
     * @param identity 变更前持久化身份
     * @param status 目标状态
     * @param reason 固定原因
     * @return 以原连接栅栏和当前平台时刻形成的事件输入
     */
    private AgentTypes.PresenceChange change(AgentRepository.Secret identity,String status,String reason) {
        var connection=new AgentTypes.Connection(identity.agent().id(),identity.gatewayId(),identity.connectionId(),identity.agent().connectionEpoch(),identity.generation());
        return new AgentTypes.PresenceChange(connection,identity.agent().status(),status,reason,clock.instant());
    }
}
