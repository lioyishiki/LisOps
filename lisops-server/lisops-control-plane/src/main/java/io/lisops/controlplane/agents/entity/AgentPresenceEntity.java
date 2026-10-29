package io.lisops.controlplane.agents.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.Instant;
import java.util.UUID;

/**
 * 映射在线状态事务事件，事件发布状态由数据库保留。
 *
 * @param id 事件标识
 * @param agentId 探针标识
 * @param connectionEpoch 连接代际
 * @param status 生命周期状态
 * @param reason 固定事件原因
 * @param occurredAt 发生时间
 * @param publishedAt 发布时间，尚未发布时为 null
 */
@TableName("agent_presence_outbox")
public record AgentPresenceEntity(@TableId(type = IdType.INPUT) UUID id,
        UUID agentId,
        Long connectionEpoch,
        String status,
        String reason,
        Instant occurredAt,
        Instant publishedAt) {}
