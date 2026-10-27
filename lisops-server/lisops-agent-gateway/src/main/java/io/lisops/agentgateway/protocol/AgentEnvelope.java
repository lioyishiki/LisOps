package io.lisops.agentgateway.protocol;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * 探针协议的九字段信封；连接代次、序号和关联标识共同约束消息所属连接。
 *
 * @param protocolVersion 信封协议版本，当前只支持 1
 * @param messageId 当前协议消息或待响应请求的唯一标识
 * @param agentId 当前探针的协议标识
 * @param connectionEpoch 当前连接代次，协议整数范围为 1 到 2^53-1
 * @param sequence 当前连接内单调递增的入站序号，首条必须为 1
 * @param correlationId 需要响应的原请求标识，无关联关系时为 null
 * @param type 协议消息类型，决定 payload 的精确字段集合
 * @param sentAt 协议发送时间，必须使用以 Z 结尾的 UTC 表示
 * @param payload 由 type 对应的载荷契约限定的消息正文
 */
public record AgentEnvelope(int protocolVersion, String messageId, String agentId, long connectionEpoch,
                            long sequence, String correlationId, String type, String sentAt, JsonNode payload) {}
