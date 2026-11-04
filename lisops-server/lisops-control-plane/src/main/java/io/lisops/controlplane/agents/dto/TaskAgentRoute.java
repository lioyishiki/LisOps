package io.lisops.controlplane.agents.dto;

import io.lisops.contracts.EntityId;

/** 只含任务派发需要的非秘密探针和当前连接栅栏。 */
public record TaskAgentRoute(EntityId agentId,EntityId hostId,long connectionEpoch,String gatewayId,String connectionId) {}
