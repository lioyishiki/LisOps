package io.lisops.controlplane.audit.dto;

/**
 * 保持审计过滤顺序和主体文本绑定，实体过滤以规范十进制文本绑定，保留固定系统主体的 text 比较。
 *
 * @param query 验证后的分页与过滤条件
 * @param actorId 按原text列语义绑定的可空主体标识
 * @param offset 有界页偏移
 */
public record AuditSearch(AuditQuery query, String actorId, int offset) {}
