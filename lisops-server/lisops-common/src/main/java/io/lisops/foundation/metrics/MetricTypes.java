package io.lisops.foundation.metrics;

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
import java.util.UUID;

/** 定义指标协议，标签身份始终由服务端根据可信探针绑定重新生成。 */
public final class MetricTypes {
    /** 禁止实例化协议容器。 */
    private MetricTypes() {}

    /** 明确区分真实数值和平台不支持的观测。 */
    public enum Availability { AVAILABLE, UNAVAILABLE }
    /** 逐点回执；只有 STORED 才表示数据库确认已经提交。 */
    public enum AckStatus { STORED, RETRY, REJECTED, UNAVAILABLE }
    /** 有界聚合白名单；RAW 不进行时间桶聚合。 */
    public enum Aggregation { RAW, AVG, MIN, MAX, SUM, COUNT, LAST }

    /**
     * 单个观测的稳定关联、目录名、有限维度和采样信息。
     * @param sampleId 跨重传稳定的关联标识，不进入时序标签
     * @param metric 冻结目录中的版本化名称
     * @param dimensions 目录批准且已经登记的有限枚举
     * @param collectedAt UTC 整数毫秒
     * @param value 真实有限观测，UNAVAILABLE 时必须为空
     * @param sampleAgeMs 采样至本次发送的单调时钟年龄
     * @param availability 是否取得有效观测
     * @param reason 不可用时的固定原因码
     */
    public record Sample(@NotNull UUID sampleId, @NotBlank @Size(max=128) String metric,
                         @NotNull @Size(max=1) Map<String,String> dimensions, @Min(1) long collectedAt,
                         Double value, @Min(0) @Max(86400000) long sampleAgeMs,
                         @NotNull Availability availability, @Size(max=64) String reason) {}

    /**
     * 批次只包含观测，完整传输帧另受 256KiB 上限约束。
     * @param samples 最多 200 个独立观测
     */
    public record Batch(@NotNull @Size(min=1,max=200) List<@Valid Sample> samples) {}

    /**
     * 网关通过机器边界转交的可信连接上下文。
     * @param hostId 当前凭据绑定的主机
     * @param agentId 当前探针
     * @param connectionEpoch 当前连接代际
     * @param gatewayId 当前网关实例
     * @param connectionId 当前具体连接
     * @param credentialVersion 当前凭据版本
     * @param recoveryGeneration 当前恢复代际
     * @param samples 最多 200 个观测
     */
    public record Ingest(@NotNull EntityId hostId, @NotNull EntityId agentId, @Min(1) long connectionEpoch,
                         @NotBlank @Size(max=128) String gatewayId, @NotBlank @Size(max=128) String connectionId,
                         @Min(1) long credentialVersion, @NotBlank @Size(max=64) String recoveryGeneration,
                         @NotNull @Size(min=1,max=200) List<@Valid Sample> samples) {}

    /**
     * 单点结果不暴露内部哈希和接收台账键。
     * @param sampleId 本次观测关联
     * @param status 明确成功、暂缓、永久拒绝或不可用
     * @param reason 固定原因码
     */
    public record PointAck(UUID sampleId, AckStatus status, String reason) {}

    /**
     * 部分成功批次的逐点结果。
     * @param points 与输入顺序一致的回执
     */
    public record Ack(List<PointAck> points) {}

    /**
     * 丢弃事实中的精确关联，不包含指标数值。
     * @param sampleId 原采样关联
     * @param pointKeyHash 完整服务端规范点摘要，已有原台账时须精确一致
     */
    public record LostPoint(@NotNull UUID sampleId, @NotBlank @Size(min=64,max=64) String pointKeyHash) {}

    /**
     * 有界无值丢弃摘要，仅提供损失可见性，不改变指标接收状态。
     * @param spoolGeneration 持久缓冲代际
     * @param lossSeq 同一代际单调序号
     * @param points 最多二百个精确关联
     * @param count 本条精确关联数量
     * @param reason 固定丢弃原因
     * @param from 最早采样 UTC 毫秒
     * @param to 最晚采样 UTC 毫秒
     * @param summaryIncomplete 是否存在未能逐点保存的损失
     * @param missingSummaryCount 摘要自身过期或容量淘汰的有界计数
     */
    public record LossSummary(@NotNull UUID spoolGeneration,@Min(1) @Max(9007199254740991L) long lossSeq,
                              @NotNull @Size(max=200) List<@Valid LostPoint> points,@Min(0) int count,
                              @NotBlank @Size(max=64) String reason,@Min(1) long from,@Min(1) long to,
                              boolean summaryIncomplete,@Min(0) @Max(9007199254740991L) long missingSummaryCount) {}

    /**
     * 带可信连接栅栏的无值摘要转交。
     * @param hostId 当前授权主机
     * @param agentId 当前探针
     * @param connectionEpoch 当前连接代际
     * @param gatewayId 当前网关实例
     * @param connectionId 当前连接
     * @param credentialVersion 当前凭据版本
     * @param recoveryGeneration 当前恢复代际
     * @param summary 有界丢弃摘要
     */
    public record DiscardIngest(@NotNull EntityId hostId,@NotNull EntityId agentId,@Min(1) long connectionEpoch,
                                @NotBlank String gatewayId,@NotBlank String connectionId,@Min(1) long credentialVersion,
                                @NotBlank String recoveryGeneration,@NotNull @Valid LossSummary summary) {}

    /**
     * 摘要回执不能作为任何指标点的成功回执。
     * @param received 是否提交摘要台账
     * @param lossVisibility COMPLETE 或 UNKNOWN_LOSS
     */
    public record DiscardAck(boolean received,String lossVisibility) {}

    /**
     * 一条固定系列，不接受任意 selector。
     * @param metric 冻结目录名称
     * @param dimensions 已登记的有限维度
     */
    public record Series(@NotBlank @Size(max=128) String metric, @NotNull @Size(max=1) Map<String,String> dimensions) {}

    /**
     * 受控主机查询，窗口为半开区间。
     * @param agentId 主机下的明确探针
     * @param series 最多 20 条不同系列
     * @param from 包含的起点
     * @param to 不包含的终点
     * @param stepSeconds 15 秒至一小时的步长
     * @param aggregation 固定聚合类型
     */
    public record Query(@NotNull EntityId agentId, @NotNull @Size(min=1,max=20) List<@Valid Series> series,
                        @NotNull Instant from, @NotNull Instant to, @Min(15) @Max(3600) int stepSeconds,
                        @NotNull Aggregation aggregation) {}

    /**
     * 已确认逻辑点或聚合桶，空洞不会被补零。
     * @param collectedAt 采样或桶起点的 UTC 毫秒
     * @param value 确认后从 VM 读取并逻辑去重的数值
     * @param quality 来源质量集合
     * @param logicalPoints 桶内逻辑点个数
     */
    public record ChartPoint(long collectedAt, double value, Set<String> quality, int logicalPoints) {}

    /**
     * 系列结果及未确认缺口数，不返回原始点摘要。
     * @param series 请求的固定系列
     * @param unit 目录单位，仅作为元数据
     * @param points 确认逻辑点或非空聚合桶
     * @param unconfirmedPoints VM 原点中未确认的逻辑身份数量
     * @param latest 最近有效实时确认点，缺少时为空
     * @param missingReasons 最近明确不可用原因或 SOURCE_GAP，不代表数值为零
     */
    public record SeriesResult(Series series, String unit, List<ChartPoint> points, int unconfirmedPoints, ChartPoint latest,Set<String> missingReasons) {}

    /**
     * 图表查询结果与明确保留边界。
     * @param series 有界系列结果
     * @param rawRetentionSeconds 原始逻辑窗口，固定七天
     * @param downsampling30dAvailable 当前未部署三十天下采样
     */
    public record QueryResult(List<SeriesResult> series, int rawRetentionSeconds, boolean downsampling30dAvailable) {}
}
