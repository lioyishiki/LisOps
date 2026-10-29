package io.lisops.controlplane.agents.service.impl;

import io.lisops.controlplane.agents.dto.AgentTypes;
import io.lisops.controlplane.agents.service.AgentCredentialService;
import io.lisops.controlplane.agents.service.AgentEpochAllocator;
import io.lisops.controlplane.audit.service.AuditWriter;
import io.lisops.foundation.http.ApiException;
import io.lisops.foundation.security.TrustedRecovery;
import io.lisops.controlplane.agents.entity.AgentEpochEntity;
import io.lisops.controlplane.agents.repository.AgentConnectionRepository;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 以数据库单调序号隔离探针连接，防止旧连接覆盖新连接。 */
@Service("agentEpochAllocator")
public class AgentEpochAllocatorImpl implements AgentEpochAllocator {
    private static final long MAX_EPOCH=9007199254740991L;
    private final AgentConnectionRepository connections;
    private final AgentCredentialService credentials;
    private final TrustedRecovery recovery;
    private final AuditWriter audit;

    /**
     * 注入数据库、探针认证与恢复权威，确保代际分配使用统一事务。
     *
     * @param connections 连接分配及在线事件仓储
     * @param credentials 探针凭据认证与引导注册服务
     * @param recovery 提供已验证签名清单与当前代际的恢复权威
     * @param audit 写入固定标识符事件的事务审计服务
     */
    public AgentEpochAllocatorImpl(AgentConnectionRepository connections,AgentCredentialService credentials,TrustedRecovery recovery,AuditWriter audit) {
        this.connections=connections; this.credentials=credentials; this.recovery=recovery; this.audit=audit;
    }

    /**
     * 对请求标识加事务锁，幂等分配数据库代际后替换当前连接身份。
     *
     * @param request 带请求标识的连接分配请求，用于幂等重试
     * @return 本请求唯一持久化的连接代际与恢复代际
     * @throws ApiException 身份、恢复代际或数据库高水位不满足连接分配条件
     */
    @Transactional
    public AgentTypes.Allocated allocate(AgentTypes.Allocation request) {
        // 同一请求先取事务锁，避免并发重试各自分配序号后才碰到唯一约束。
        connections.lockRequest(request.requestId());
        var identity=credentials.authenticate(new AgentTypes.Authentication(request.agentId(),request.credential()));
        if (!identity.recoveryGeneration().equals(request.recoveryGeneration())) throw AgentCredentialServiceImpl.rejected();
        // 高水位来自已签名恢复权威；即使数据库回滚也不能从旧序号重新开始。
        long floor=trustedFloor(request.recoveryGeneration());
        var previous=connections.allocation(request.requestId());
        if (previous!=null) return replay(request,previous,floor);
        long epoch=nextEpoch(floor);
        connections.insertAllocation(request,epoch);
        replaceConnection(request,epoch);
        return new AgentTypes.Allocated(request.agentId(),epoch,request.recoveryGeneration());
    }

    /**
     * 仅在业务已开放且签名高水位合法时允许分配，恢复信息异常时拒绝降级。
     *
     * @param generation 目标身份或证明绑定的恢复代际
     * @return 当前签名恢复清单允许分配的连接代际下界
     * @throws ApiException 当前恢复权威不可用或连接代际下界不合法
     */
    private long trustedFloor(String generation) {
        var snapshot=recovery.snapshot();
        var high=snapshot.manifest().path("epochHighWaterH");
        if (!snapshot.manifest().path("businessOpen").isBoolean() || !snapshot.manifest().path("businessOpen").booleanValue()
                || !generation.equals(snapshot.current().generation()) || !high.isIntegralNumber() || !high.canConvertToLong()
                || high.longValue()<0 || high.longValue()>=MAX_EPOCH) throw unavailable();
        return high.longValue();
    }

    /**
     * 锁定全局分配器并递增，确保新序号高于可信下界且不超出协议安全整数范围。
     *
     * @param floor 由可信恢复清单规定的连接代际下界
     * @return 严格大于分配前高水位且处于协议安全整数范围的新代际
     * @throws ApiException 持久化高水位不可用或下一代际超过协议安全整数范围
     */
    private long nextEpoch(long floor) {
        Long high=connections.lockHighWater();
        if (high==null || high<floor || high>=MAX_EPOCH) throw unavailable();
        long epoch=high+1;
        connections.advanceHighWater(epoch);
        return epoch;
    }

    /**
     * 仅重放仍属于当前连接且高于恢复下界的同一分配请求。
     *
     * @param request 带请求标识的连接分配请求，用于幂等重试
     * @param previous 同一请求已经持久化的连接分配记录
     * @param floor 由可信恢复清单规定的连接代际下界
     * @return 本请求唯一持久化的连接代际与恢复代际
     * @throws ApiException 幂等请求改绑到其他身份，或原分配已经不再是当前有效连接
     */
    private AgentTypes.Allocated replay(AgentTypes.Allocation request,AgentEpochEntity previous,long floor) {
        Long current=connections.connectionEpoch(request.agentId());
        if (!matches(previous,request) || previous.epoch()<=floor || current==null || current.longValue()!=previous.epoch()) throw conflict();
        return new AgentTypes.Allocated(request.agentId(),previous.epoch(),request.recoveryGeneration());
    }

    /**
     * 保存新连接栅栏并先标记离线，等待有效心跳确认上线。
     *
     * @param request 带请求标识的连接分配请求，用于幂等重试
     * @param epoch 需要核对或写入的连接代际序号
     */
    private void replaceConnection(AgentTypes.Allocation request,long epoch) {
        String oldStatus=connections.status(request.agentId());
        connections.replaceConnection(request,epoch);
        audit.event("agent-gateway","agent:connection-replace",request.agentId().toString(),"SUCCESS");
        if ("ONLINE".equals(oldStatus)) {
            connections.replacementEvent(request.agentId(),epoch);
            audit.event("agent-gateway","agent:offline",request.agentId().toString(),"SUCCESS");
        }
    }

    /**
     * 核对已持久化分配的探针、网关、连接与恢复代际，拒绝请求标识改绑。
     * @param previous 原分配实体
     * @param request 当前重试请求
     * @return 所有身份字段均与原分配一致时为 true
     */
    private static boolean matches(AgentEpochEntity previous,AgentTypes.Allocation request) {
        return previous.agentId().equals(request.agentId()) && previous.gatewayId().equals(request.gatewayId())
                && previous.connectionId().equals(request.connectionId()) && previous.recoveryGeneration().equals(request.recoveryGeneration());
    }
    /**
     * 构造已失效或与原分配内容冲突的请求错误。
     *
     * @return 错误码为 {@code AGENT_EPOCH_CONFLICT} 的业务异常对象，由调用方决定何时抛出
     */
    private static ApiException conflict() { return new ApiException("AGENT_EPOCH_CONFLICT","连接分配请求已失效或冲突",HttpStatus.CONFLICT); }
    /**
     * 高水位或恢复权威不可信时中止分配，禁止退回本地序号。
     *
     * @return 错误码为 {@code AGENT_EPOCH_UNAVAILABLE} 的业务异常对象，由调用方决定何时抛出
     */
    private static ApiException unavailable() { return new ApiException("AGENT_EPOCH_UNAVAILABLE","连接代际分配暂时不可用",HttpStatus.SERVICE_UNAVAILABLE); }
}
