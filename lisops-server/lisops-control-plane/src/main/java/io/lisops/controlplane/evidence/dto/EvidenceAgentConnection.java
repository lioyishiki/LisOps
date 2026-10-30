package io.lisops.controlplane.evidence.dto;

import io.lisops.contracts.EntityId;

/**
 * 授权时冻结最新在线探针身份。
 *
 * @param agentId 当前探针
 * @param connectionEpoch 当前连接代际
 */
public record EvidenceAgentConnection(EntityId agentId, long connectionEpoch) {}
