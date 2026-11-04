package io.lisops.controlplane.task.dto;

import io.lisops.contracts.EntityId;
import io.lisops.contracts.task.TaskStatus;
import jakarta.validation.constraints.*;
import java.time.Instant;

/** 已通过连接身份验证后进一步严格解析的 Agent 任务载荷。 */
public final class TaskExecutionPayloads {
    /** 禁止实例化合同容器。 */
    private TaskExecutionPayloads() {}
    /** 执行开始确认与固定拒绝原因。 */
    public record Ack(@NotNull EntityId taskId,@Min(1) int attempt,@Pattern(regexp="[0-9a-f]{64}") @NotNull String commandHash,
                       @Pattern(regexp="STARTED|REJECTED") @NotNull String status, Long pid, Instant startedAt,
                       @Size(max=128) String reason) {}
    /** 两流使用同一递增index与字节预算。 */
    public record Output(@NotNull EntityId taskId,@Min(1) int attempt,@Pattern(regexp="[0-9a-f]{64}") @NotNull String commandHash,
                          @Min(0) @Max(1023) long index,@Pattern(regexp="stdout|stderr") @NotNull String stream,
                          @NotNull String text) {}
    /** 最终结果必须带完整输出摘要；requiresManualReview=true不是可信终止证明。 */
    public record Result(@NotNull EntityId taskId,@Min(1) int attempt,@Pattern(regexp="[0-9a-f]{64}") @NotNull String commandHash,
                          @NotNull TaskStatus status,Integer exitCode,Instant startedAt,@NotNull Instant finishedAt,
                          boolean requiresManualReview,@Size(max=128) String reason,boolean truncated,
                          @Min(0) @Max(1024) int outputChunks,@Min(0) @Max(1048576) int outputBytes,
                          @NotNull @Pattern(regexp="[0-9a-f]{64}") String outputHash) {}
}
