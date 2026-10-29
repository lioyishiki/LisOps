package io.lisops.controlplane.evidence.dto;

import com.fasterxml.jackson.databind.JsonNode;
import io.lisops.contracts.EntityId;
import java.time.Instant;

/**
 * 内部实际来源读取结果，不能通过HTTP直接提交。
 * @param hostId 授权主机
 * @param agentId 指标来源探针，可为空
 * @param type 来源类型
 * @param name 固定来源名称
 * @param content 实际读取结果
 * @param from 可选窗口起点
 * @param to 可选窗口终点
 */
public record DiagnosticSource(EntityId hostId,EntityId agentId,EvidenceTypes.Type type,String name,JsonNode content,Instant from,Instant to) {}
