package io.lisops.controlplane.audit.dto;

import io.lisops.contracts.EntityId;
import java.util.List;

/** 保存审计分页与失败变更的数据合同。 */
public final class AuditTypes {
    /** 工具式数据合同不能实例化。 */
    private AuditTypes() {}

    /**
     * 承载当前页记录、总数和分页边界。
     *
     * @param items 当前页的记录列表，当前页无匹配记录时为空列表
     * @param total 当前过滤范围内全部记录数量
     * @param page 从 1 开始的请求页码
     * @param size 每页记录数，业务查询上限为 100
     */
    public record Page(List<AuditEvent> items, long total, int page, int size) {}

    /**
     * 只保留已认证用户、实际目标和固定失败结果。
     * @param actorId 本请求已经通过权威认证的用户
     * @param hostId 明确写请求指向的主机
     * @param action 固定业务动作
     * @param outcome DENIED 或 FAILURE
     */
    public record FailedChange(EntityId actorId,EntityId hostId,String action,String outcome) {}
}
