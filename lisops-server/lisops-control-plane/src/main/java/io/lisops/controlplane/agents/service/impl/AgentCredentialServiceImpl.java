package io.lisops.controlplane.agents.service.impl;

import io.lisops.contracts.EntityId;
import io.lisops.controlplane.agents.dto.AgentTypes;
import io.lisops.controlplane.agents.repository.AgentRepository;
import io.lisops.controlplane.agents.service.AgentCredentialService;
import io.lisops.controlplane.agents.validation.AgentText;
import io.lisops.controlplane.audit.service.AuditWriter;
import io.lisops.controlplane.registration.service.RegistrationCredentialConsumer;
import io.lisops.foundation.http.ApiException;
import io.lisops.foundation.security.SecuritySecrets;
import io.lisops.foundation.security.TrustedRecovery;
import java.util.List;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 将一次性注册凭证兑换为探针身份，并验证身份摘要与恢复代际。 */
@Service("agentCredentialService")
public class AgentCredentialServiceImpl implements AgentCredentialService {
    private static final Set<String> POLICY = Set.of("BASIC_INFO","HEARTBEAT","METRICS","PROCESS_SNAPSHOT","LOG_WINDOW","TASK_EXECUTION");
    private final AgentRepository agents;
    private final RegistrationCredentialConsumer bootstrap;
    private final TrustedRecovery recovery;
    private final AuditWriter audit;

    /**
     * 注入身份存储、一次性凭证消费、恢复权威和事务审计依赖。
     *
     * @param agents 持久化探针身份、凭据摘要和连接状态的仓储
     * @param bootstrap 原子消费主机一次性注册凭证的服务
     * @param recovery 提供已验证签名清单与当前代际的恢复权威
     * @param audit 写入固定标识符事件的事务审计服务
     */
    public AgentCredentialServiceImpl(AgentRepository agents, RegistrationCredentialConsumer bootstrap, TrustedRecovery recovery, AuditWriter audit) {
        this.agents=agents; this.bootstrap=bootstrap; this.recovery=recovery; this.audit=audit;
    }

    /**
     * 原子消费一次性引导凭证并创建探针；数据库只保存新凭据摘要。
     *
     * @param request 一次性引导注册请求，包含目标主机、平台和声明能力
     * @return 包含本次新凭据明文的身份响应，调用方应安全保存且不得记录日志
     */
    @Transactional
    public AgentTypes.Identity register(AgentTypes.Registration request) {
        AgentText.requireBounded(request.name(),128);
        var binding=bootstrap.consume(request.hostId(),request.bootstrapToken());
        EntityId id=agents.newIdentity();
        // 明文只用于此次身份响应；持久层与默认文本输出都不能保存它。
        String secret=SecuritySecrets.randomToken();
        var created=new AgentRepository.NewAgent(id,binding.id(),request,SecuritySecrets.sha256(secret),binding.recoveryGeneration(),effective(request.capabilities()));
        agents.insert(created);
        audit.event("agent-bootstrap","agent:register",id.toString(),"SUCCESS");
        return identity(id,binding.recoveryGeneration(),secret);
    }

    /**
     * 校验凭据规范格式、当前恢复代际、撤销状态和恒定时间摘要比对。
     *
     * @param request 待验证探针标识及完整身份凭据
     * @return 已通过当前代际与摘要校验的探针身份及凭据版本
     * @throws ApiException 探针凭据格式、摘要、恢复代际或撤销状态不满足认证要求
     */
    @Transactional
    public AgentTypes.Authenticated authenticate(AgentTypes.Authentication request) {
        String generation=recovery.current().generation();
        var secret=agents.secret(request.agentId());
        String[] parts=request.credential().split("\\.",-1);
        if (parts.length!=4 || !parts[0].equals("lisagent2") || !parts[1].matches("[A-Za-z0-9_-]{43}")
                || !parts[2].equals(request.agentId().toString()) || !parts[3].matches("[A-Za-z0-9_-]{43}")) throw rejected();
        if (secret.agent().revokedAt()!=null || !SecuritySecrets.equal(generation,secret.generation())
                || !SecuritySecrets.equal(generation,parts[1]) || !SecuritySecrets.equal(secret.digest(),SecuritySecrets.sha256(parts[3]))) throw rejected();
        var agent=secret.agent();
        return new AgentTypes.Authenticated(agent.id(),agent.hostId(),generation,agent.platform(),agent.capabilities(),secret.credentialVersion());
    }

    /**
     * 仅启用已实现的基础信息、心跳、指标与类型化只读证据能力。
     *
     * @param declared 探针声明的能力列表，可能包含尚未开放的能力
     * @return 去重排序的有效能力，未知能力不会自动获得执行权限
     */
    static List<String> effective(List<String> declared) { return declared.stream().filter(POLICY::contains).distinct().sorted().toList(); }
    /**
     * 组装包含版本、恢复代际和探针标识的一次性明文凭据响应。
     *
     * @param id 目标探针的唯一标识
     * @param generation 目标身份或证明绑定的恢复代际
     * @param secret 只在本次签发响应公开的高熵凭据秘密
     * @return 包含本次新凭据明文的身份响应，调用方应安全保存且不得记录日志
     */
    static AgentTypes.Identity identity(EntityId id,String generation,String secret) {
        return new AgentTypes.Identity(id,"lisagent2."+generation+"."+id+"."+secret,generation);
    }
    /**
     * 返回统一身份拒绝错误，避免泄露具体凭据校验失败原因。
     *
     * @return 错误码为 {@code AGENT_IDENTITY_REJECTED} 的业务异常对象，由调用方决定何时抛出
     */
    static ApiException rejected() { return new ApiException("AGENT_IDENTITY_REJECTED","探针身份无效",HttpStatus.UNAUTHORIZED); }
}
