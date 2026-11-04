package io.lisops.controlplane.task.dto;

import io.lisops.contracts.EntityId;
import io.lisops.contracts.task.TaskStatus;
import jakarta.validation.constraints.*;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/** 定义任务 API 的严格输入及不含凭据的状态、事件与输出视图。 */
public final class TaskDtos {
    /** 禁止实例化合同容器。 */
    private TaskDtos() {}

    /** 提交显式执行意图；恢复代际、目录版本和摘要由服务端生成。 */
    public record Create(@NotNull EntityId hostId, @NotBlank String commandId,
                         @NotNull Map<String, Object> parameters, @Min(1) @Max(300) int timeoutSeconds,
                         @NotBlank @Pattern(regexp="[A-Za-z0-9_.:-]{8,128}") String idempotencyKey) {}
    /** 独立审批操作只绑定既有任务版本，不允许替换执行内容。 */
    public record Approval(@Min(0) long version, @NotBlank @Size(max=512) String reason) {}
    /** 取消是请求，必须确认未开始或进程已终止才能终结。 */
    public record Cancel(@Min(0) long version, @NotBlank @Size(max=512) String reason) {}
    /** 人工复核仅追加结论，不隐式重执行或抹除原始未知事实。 */
    public record Review(@Min(0) long version, @NotBlank @Size(max=1024) String conclusion) {}
    /** 安全重试创建新意图和新审批，原任务及原结果保持终态。 */
    public record Retry(@Min(0) long version,
                        @NotBlank @Pattern(regexp="[A-Za-z0-9_.:-]{8,128}") String idempotencyKey,
                        @NotBlank @Size(max=512) String reason) {}
    /** 任务状态与不可变执行来源。 */
    public record TaskView(EntityId id, EntityId hostId, EntityId ownerId, String commandId,
                           Map<String,Object> parameters, TaskStatus status, int attempt, long version,
                           int timeoutSeconds, String commandHash, String recoveryGeneration, Instant deadline,
                           boolean requiresManualReview, String reviewReason, boolean cancelRequested,
                           boolean executionReleased, Instant createdAt, Instant updatedAt, EntityId sourcePlanId,
                           Long sourcePlanVersion, EntityId sourceRunId, Instant scheduledAtUtc, boolean truncated, int outputBytes,
                           EntityId retryOfTaskId, Integer retryOfAttempt) {}
    /** 追加式任务事件，文本经过服务端脱敏且不承载自由命令。 */
    public record Event(EntityId id, EntityId taskId, String type, String reason, EntityId actorId, Instant occurredAt) {}
    /** 输出沿共享一 MiB 字节预算持久保存，分页读取避免大响应。 */
    public record OutputChunk(int attempt, long sequence, String stream, String text, boolean truncated) {}
    /** 有界分页结果。 */
    public record Page<T>(List<T> items, long total, int page, int size) {}
}
