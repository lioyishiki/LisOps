package io.lisops.controlplane.alerts.dto;

import io.lisops.contracts.EntityId;
import io.lisops.foundation.metrics.MetricTypes;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/** 固定阈值规则、告警生命周期和站内通知的数据边界。 */
public final class AlertTypes {
    /** 禁止实例化类型容器。 */
    private AlertTypes() {}

    /** 触发和恢复独立选取比较符，支持迟滞。 */
    public enum Operator {
        GT, GTE, LT, LTE;
        /**
         * 比较已经验证为有限数的观测与配置阈值。
         * @param observed VM 返回的有限观测
         * @param threshold 规则阈值
         * @return 当前观测是否满足比较
         */
        public boolean matches(double observed, double threshold) {
            return switch (this) { case GT -> observed > threshold; case GTE -> observed >= threshold;
                case LT -> observed < threshold; case LTE -> observed <= threshold; };
        }
    }
    /** 对用户展示的告警级别。 */
    public enum Severity { WARNING, CRITICAL }
    /** 独立区分阈值异常与无数据。 */
    public enum Kind { THRESHOLD, NO_DATA }
    /** 确认仅表示人工知悉，不表示恢复。 */
    public enum Status { FIRING, ACKNOWLEDGED, RESOLVED }

    /**
     * 规则写入请求；host/agent/series 创建后不可更换。
     * @param hostId 授权主机
     * @param agentId 该主机的探针
     * @param name 规则显示名
     * @param metric 固定目录指标
     * @param dimensions 已登记维度
     * @param triggerOperator 触发比较符
     * @param triggerThreshold 触发有限阈值
     * @param recoveryOperator 恢复比较符
     * @param recoveryThreshold 恢复有限阈值
     * @param severity 展示级别
     * @param enabled 是否评估
     * @param version 更新/删除时的乐观锁版本
     */
    public record RuleRequest(@NotNull EntityId hostId, @NotNull EntityId agentId, @NotBlank @Size(max=128) String name,
            @NotBlank @Size(max=128) String metric, @NotNull @Size(max=1) Map<String,String> dimensions,
            @NotNull Operator triggerOperator, double triggerThreshold, @NotNull Operator recoveryOperator,
            double recoveryThreshold, @NotNull Severity severity, boolean enabled, @Min(0) long version) {}

    /**
     * 当前规则及审计时间。
     * @param id 规则标识
     * @param configuration 规则配置与版本
     * @param createdAt 首次创建时间
     * @param updatedAt 最近修改时间
     */
    public record Rule(EntityId id, RuleRequest configuration, Instant createdAt, Instant updatedAt) {}

    /**
     * 不包含原始指标值的告警事实。
     * @param id 生命周期标识
     * @param ruleId 来源规则
     * @param ruleVersion 触发时规则版本
     * @param hostId 主机
     * @param agentId 探针
     * @param kind 阈值或无数据
     * @param status 生命周期状态
     * @param severity 展示级别
     * @param startedAt 首次触发时间
     * @param resolvedAt 已恢复时间，未恢复为空
     * @param acknowledgedAt 人工确认时间，未确认为空
     * @param acknowledgedBy 确认用户，未确认为空
     * @param reason 固定原因码
     */
    public record Alert(EntityId id, EntityId ruleId, long ruleVersion, EntityId hostId, EntityId agentId, Kind kind,
            Status status, Severity severity, Instant startedAt, Instant resolvedAt,
            Instant acknowledgedAt, EntityId acknowledgedBy, String reason) {}

    /**
     * 当前页与过滤总数。
     * @param <T> 公开条目类型
     * @param items 当前页条目
     * @param total 过滤总数
     * @param page 从一开始的页码
     * @param size 每页条数
     */
    public record Page<T>(List<T> items, long total, int page, int size) {}

    /**
     * 站内通知唯一关联业务事件。
     * @param id 通知标识
     * @param eventId 稳定业务事件
     * @param hostId 主机
     * @param alertId 告警生命周期
     * @param eventType 触发/恢复事件
     * @param occurredAt 业务发生时间
     */
    public record Notification(EntityId id, EntityId eventId, EntityId hostId, EntityId alertId, String eventType, Instant occurredAt) {}

    /**
     * 人工恢复结果不代表Broker或通知已成功。
     * @param alertId 告警周期
     * @param publishEvents 恢复发布的事件数
     * @param consumeEvents 恢复消费的事件数
     */
    public record RetryResult(EntityId alertId,int publishEvents,int consumeEvents) {}

    /**
     * 唯一业务事件时间线。
     * @param eventId 稳定事件
     * @param eventType 触发/恢复
     * @param occurredAt 原始业务时刻
     */
    public record Event(EntityId eventId,String eventType,Instant occurredAt) {}

    /**
     * 详情不含PG指标值，metricQuery必须继续通过VM授权入口执行。
     * @param alertId 告警生命周期
     * @param ruleVersion 触发版本
     * @param ruleAtTrigger 历史规则
     * @param windowStart 复查起点
     * @param windowEnd 复查终点
     * @param source 唯一指标来源
     * @param rawAvailable 是否仍在七天原始窗内
     * @param metricQuery 受控查询，过期时为空
     * @param events 真实业务时间线
     */
    public record Detail(EntityId alertId,long ruleVersion,AlertTypes.Rule ruleAtTrigger,Instant windowStart,Instant windowEnd,
            String source,boolean rawAvailable,MetricTypes.Query metricQuery,List<Event> events) {}

    /**
     * 有界查询参数。
     * @param hostId 可选主机
     * @param status 可选状态
     * @param page 页码
     * @param size 页大小
     */
    public record Filter(EntityId hostId,AlertTypes.Status status,int page,int size) {}
}
