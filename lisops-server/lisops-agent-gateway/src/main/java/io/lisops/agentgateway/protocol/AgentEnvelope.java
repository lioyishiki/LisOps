package io.lisops.agentgateway.protocol;

import com.fasterxml.jackson.databind.JsonNode;

/** 探针协议的九字段信封；连接代次、序号和关联标识共同约束消息所属连接。 */
public record AgentEnvelope(int protocolVersion, String messageId, String agentId, long connectionEpoch,
                            long sequence, String correlationId, String type, String sentAt, JsonNode payload) {}
