package io.lisops.controlplane.schedule.dto;

import io.lisops.contracts.EntityId;
import java.time.Instant;

/** MyBatis持久投影只保存真实列，JSON配置由仓储统一编解码。 */
public final class ScheduleRows {
    /** 持久投影容器不可实例化。 */
    private ScheduleRows() {}
    /** 计划当前行与租约栅栏。 */
    public record Plan(EntityId id, EntityId ownerId, String configuration, long version, String planHash,
            int catalogVersion, String commandHash, String recoveryGeneration, boolean enabled, Instant nextFireAt, String blockedReason,
            String leaseOwner, Instant leaseUntil, long fencingToken, Instant createdAt, Instant updatedAt) {}
    /** 当前事务的有界领取命令。 */
    public record Claim(String generation, String leaseOwner, int limit) {}
    /** 只有同一代际、版本、租约拥有者和栅栏可以提交。 */
    public record Lease(EntityId planId, long version, String generation, String leaseOwner, long fencingToken) {}
    /** 完整持久化写命令避免在Mapper暴露长参数列表。 */
    public record Write(EntityId id, EntityId ownerId, String configuration, long version,
            String planHash, int catalogVersion, String commandHash, String generation, Instant nextFireAt) {}
    /** 有限审批及原始可信代际。 */
    public record Approval(EntityId id, EntityId planId, long planVersion, String planHash, String policy,
            EntityId approvedBy, String generation, Instant windowStart, Instant windowEnd,
            Instant expiresAt, Instant scheduledAtUtc, Instant consumedAt, Instant revokedAt) {}
    /** 不可变触发事实及任务来源。 */
    public record Run(EntityId id, EntityId planId, long planVersion, EntityId hostId, Instant scheduledAtUtc,
            Instant actualAt, String outcome, String reason, EntityId taskId, long skippedCount,
            String planHash, String recoveryGeneration) {}
    /** 活动占位保存任务标识，结果未知不能只凭超时释放。 */
    public record Active(EntityId planId, EntityId hostId, EntityId runId, EntityId taskId) {}
}
