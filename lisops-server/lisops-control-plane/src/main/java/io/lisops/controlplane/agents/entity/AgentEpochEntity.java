package io.lisops.controlplane.agents.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import io.lisops.contracts.EntityId;
import java.time.Instant;
import java.util.UUID;

/**
 * 映射持久化连接分配，普通插入复用 MyBatis-Plus 并保留数据库创建时间默认值。
 *
 * @param requestId 幂等请求标识
 * @param agentId 探针标识
 * @param gatewayId 网关实例
 * @param connectionId 具体连接
 * @param recoveryGeneration 恢复代际
 * @param epoch 单调连接代际
 * @param createdAt 数据库创建时间
 */
@TableName("agent_epoch_allocations")
public record AgentEpochEntity(@TableId(type = IdType.INPUT) UUID requestId,
        EntityId agentId,
        String gatewayId,
        String connectionId,
        String recoveryGeneration,
        Long epoch,
        Instant createdAt) {}
