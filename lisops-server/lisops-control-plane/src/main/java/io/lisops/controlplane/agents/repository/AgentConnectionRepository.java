package io.lisops.controlplane.agents.repository;

import io.lisops.contracts.EntityId;
import io.lisops.controlplane.agents.dto.AgentTypes;
import io.lisops.controlplane.agents.entity.AgentEpochEntity;
import io.lisops.controlplane.agents.entity.AgentPresenceEntity;
import io.lisops.controlplane.agents.mapper.AgentEpochMapper;
import io.lisops.controlplane.agents.mapper.AgentMapper;
import io.lisops.controlplane.agents.mapper.AgentPresenceMapper;
import io.lisops.foundation.persistence.id.SnowflakeIds;
import java.time.Instant;
import java.util.UUID;
import org.springframework.stereotype.Repository;

/** 持久化连接分配与在线事务事件，事务和可信下界校验由服务负责。 */
@Repository
public class AgentConnectionRepository {
    private final SnowflakeIds ids;
    private final AgentEpochMapper epochs;
    private final AgentMapper agents;
    private final AgentPresenceMapper presence;

    /**
     * 复用与身份更新共享事务的连接和事件 Mapper。
     * @param epochs 连接分配映射
     * @param agents 探针身份映射
     * @param presence 在线事件映射
     * @param ids 官方协调的实体雪花发号器
     */
    public AgentConnectionRepository(AgentEpochMapper epochs, AgentMapper agents, AgentPresenceMapper presence,SnowflakeIds ids) { this.ids=ids;
        this.epochs=epochs; this.agents=agents; this.presence=presence;
    }
    /**
     * 保留请求 UUID 两半异或形成的原咨询锁键。
     * @param requestId 幂等请求标识
     */
    public void lockRequest(UUID requestId) { epochs.lockRequest(requestId.getMostSignificantBits() ^ requestId.getLeastSignificantBits()); }
    /**
     * 查询幂等请求已分配记录。
     * @param requestId 请求标识
     * @return 已有分配；尚未分配时为 null
     */
    public AgentEpochEntity allocation(UUID requestId) { return epochs.findAllocation(requestId); }
    /**
     * 锁定全局高水位，供服务核对可信下界。
     * @return 当前高水位
     */
    public Long lockHighWater() { return epochs.lockHighWater(); }
    /**
     * 推进已锁定的分配器高水位。
     * @param epoch 新连接代际
     */
    public void advanceHighWater(long epoch) { epochs.advanceHighWater(epoch); }
    /**
     * 复用框架插入请求分配，数据库生成创建时间。
     * @param request 已认证连接请求
     * @param epoch 已分配连接代际
     */
    public void insertAllocation(AgentTypes.Allocation request, long epoch) {
        epochs.insert(new AgentEpochEntity(request.requestId(),request.agentId(),request.gatewayId(),request.connectionId(),
                request.recoveryGeneration(),epoch,null));
    }
    /**
     * 读取当前连接代际供请求重放核对。
     * @param agentId 探针标识
     * @return 当前连接代际
     */
    public Long connectionEpoch(EntityId agentId) { return agents.connectionEpoch(agentId); }
    /**
     * 读取替换前在线状态。
     * @param agentId 探针标识
     * @return 原状态
     */
    public String status(EntityId agentId) { return agents.status(agentId); }
    /**
     * 保存新连接并先转离线。
     * @param request 已认证请求
     * @param epoch 新连接代际
     */
    public void replaceConnection(AgentTypes.Allocation request, long epoch) { agents.replaceConnection(request,epoch); }
    /**
     * 为在线连接替换写入数据库时钟事件。
     * @param agentId 探针标识
     * @param epoch 替换后连接代际
     */
    public void replacementEvent(EntityId agentId, long epoch) { presence.insertReplacement(new EntityId(ids.generate()),agentId,epoch); }
    /**
     * 在业务事务中复用框架写入状态事件。
     * @param connection 连接栅栏
     * @param status 目标生命周期状态
     * @param reason 固定事件原因
     * @param now 服务端事件时间
     */
    public void insertPresence(AgentTypes.Connection connection, String status, String reason, Instant now) {
        presence.insert(new AgentPresenceEntity(new EntityId(ids.generate()),connection.agentId(),connection.connectionEpoch(),status,reason,now,null));
    }
}
