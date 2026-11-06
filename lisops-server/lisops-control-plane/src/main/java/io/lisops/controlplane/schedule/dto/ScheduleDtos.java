package io.lisops.controlplane.schedule.dto;

import io.lisops.contracts.EntityId;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 保存计划、审批和触发各自的事实，不能把一次触发展示为已经执行。 */
public final class ScheduleDtos {
    /** 合同类型容器不产生运行实例。 */
    private ScheduleDtos() {}

    /** 漏触发只能跳过，或在十五分钟窗口内补最新一次。 */
    public enum MisfirePolicy { SKIP, FIRE_ONCE_NOW }
    /** 未确认终止的旧执行必须占位，禁止累积等待任务。 */
    public enum OverlapPolicy { SKIP }
    /** 逐次审批绑定一个UTC时刻，窗口审批绑定最长二十四小时的固定内容。 */
    public enum ApprovalPolicy { EACH_RUN, FIXED_PLAN_WINDOW }
    /** 触发决策独立于任务主状态；没有创建任务的记录不能宣称执行成功。 */
    public enum RunOutcome { CREATED, SKIPPED_MISFIRE, SKIPPED_OVERLAP, BLOCKED, RECOVERY_ISOLATED }

    /** 不可变计划内容；主机、目录、时区或策略变化均要求新版本审批。 */
    public record Configuration(@NotBlank @Size(max=128) String name,
            @NotNull @Size(min=1,max=11) Set<@NotNull EntityId> hostIds,
            @NotBlank @Size(max=64) String commandId, @NotNull Map<String,Object> parameters,
            @Min(1) @Max(300) int timeoutSeconds, @NotBlank @Size(max=128) String cron,
            @NotBlank @Size(max=128) String zoneId, @NotBlank @Size(max=32) String tzdbVersion,
            @NotNull MisfirePolicy misfirePolicy, @NotNull OverlapPolicy overlapPolicy,
            @NotNull ApprovalPolicy approvalPolicy) {}

    /** CAS写入不接受owner、代际、摘要或启用状态的客户端覆盖。 */
    public record PlanWrite(@NotNull @Valid Configuration configuration, @Min(0) long version) {}
    /** 启停使用明确目标状态与当前版本，重复请求不能反转状态。 */
    public record Enable(@Min(0) long version, boolean enabled) {}
    /** 公开当前版本及服务端水位，审批内容由planHash精确绑定。 */
    public record Plan(EntityId id, EntityId ownerId, Configuration configuration, long version,
            String planHash, int catalogVersion, String commandHash, String recoveryGeneration, boolean enabled, Instant nextFireAt,
            String blockedReason, Instant createdAt, Instant updatedAt) {}
    /** 输入仅用于只读预览；空版本表示返回本JVM实际版本，计划落库仍须显式版本。 */
    public record PreviewRequest(@NotBlank @Size(max=128) String cron,
            @NotBlank @Size(max=128) String zoneId, @Size(max=32) String tzdbVersion, Instant after) {}
    /** 带偏移本地文本消除秋季重复时刻的歧义。 */
    public record Occurrence(Instant scheduledAtUtc, String localTime, String offset) {}
    /** 恰好五次预览与实际调度使用同一解析器。 */
    public record Preview(String cron, String zoneId, String tzdbVersion, List<Occurrence> occurrences) {}
    /** 审批者不能替换内容；许可窗、过期和逐次UTC边界均由服务端核验。 */
    public record ApprovalRequest(@Min(0) long version, @NotBlank String planHash,
            @NotNull Instant windowStart, @NotNull Instant windowEnd, @NotNull Instant expiresAt,
            Instant scheduledAtUtc) {}
    /** 审批查询保留消耗和撤销事实，不提供可转移的执行凭据。 */
    public record Approval(EntityId id, long planVersion, String planHash, ApprovalPolicy policy,
            EntityId approvedBy, Instant windowStart, Instant windowEnd, Instant expiresAt,
            Instant scheduledAtUtc, Instant consumedAt, Instant revokedAt) {}
    /** 触发的原始UTC时间与实际裁决时间分别保存，旧版本不改变唯一触发键。 */
    public record Run(EntityId id, EntityId planId, long planVersion, EntityId hostId,
            Instant scheduledAtUtc, Instant actualAt, RunOutcome outcome, String reason,
            EntityId taskId, long skippedCount, String planHash, String recoveryGeneration) {}
    /** 有界分页让长时间触发历史不会形成无上限响应。 */
    public record RunPage(List<Run> items, long total, int page, int size) {}
}
