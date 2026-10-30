package io.lisops.controlplane.evidence.dto;

import com.fasterxml.jackson.databind.JsonNode;
import io.lisops.contracts.EntityId;
import io.lisops.foundation.metrics.MetricTypes;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** 冻结G05生产与后续只读诊断共用的证据、来源和质量合同。 */
public final class EvidenceTypes {
    /** 禁止实例化类型容器。 */
    private EvidenceTypes() {}
    /** 仅开放两类按需OS采集，不接受命令或路径参数。 */
    public enum Type { PROCESS_SNAPSHOT, LOG_WINDOW, HOST_SUMMARY, METRICS, RECENT_CHANGES }
    /** 来源缺失与成功数据明确分开。 */
    public enum Status { AVAILABLE, UNAVAILABLE, REJECTED }
    /**
     * 浏览器只能提供批准采集参数，可信授权由Java生成。
     * @param evidenceType 进程或日志
     * @param sourceId 管理员预配置的日志源
     * @param start 日志窗口起点
     * @param end 日志窗口终点
     * @param limit 条数/进程数上限
     * @param sampleWindowMs 进程双采样间隔
     */
    public record Collect(@NotNull Type evidenceType,@Pattern(regexp="[a-z][a-z0-9_]{0,63}") String sourceId,
            Instant start,Instant end,@Min(1) @Max(200) Integer limit,@Min(250) @Max(1000) Integer sampleWindowMs) {}
    /**
     * 可信授权快照不接收外部用户字段。
     * @param userId 已认证用户
     * @param hostId 当前授权主机
     * @param action 固定动作
     * @param recoveryGeneration 当前恢复代际
     * @param permissionVersion 当前用户权限版本
     * @param policyVersion 采集策略版本
     */
    public record Authorization(EntityId userId,EntityId hostId,String action,String recoveryGeneration,long permissionVersion,String policyVersion) {}
    /**
     * 完整内部请求，Gateway另核验真实连接路由。
     * @param hostId 主机
     * @param agentId 探针
     * @param connectionEpoch 当前连接代际
     * @param correlationId 唯一关联
     * @param evidenceType 采集类型
     * @param deadline 不超过十秒的绝对截止
     * @param authorization Java生成的授权
     * @param parameters 类型化批准参数
     */
    public record Request(EntityId hostId,EntityId agentId,long connectionEpoch,UUID correlationId,Type evidenceType,
            Instant deadline,Authorization authorization,Map<String,Object> parameters) {}
    /**
     * Gateway根据真实WSS关联补充身份和接收时间。
     * @param hostId 主机
     * @param agentId 探针
     * @param connectionEpoch 当前代际
     * @param correlationId 对应请求
     * @param evidenceType 采集类型
     * @param status 真实来源可用性
     * @param reason 固定原因码
     * @param collectedAt 来源采样时间
     * @param receivedAt Gateway接收时刻
     * @param source 固定来源标识
     * @param truncated 是否截断
     * @param quality 质量原因
     * @param content 有界JSON证据内容
     */
    public record Response(EntityId hostId,EntityId agentId,long connectionEpoch,UUID correlationId,Type evidenceType,
            Status status,String reason,Instant collectedAt,Instant receivedAt,String source,boolean truncated,
            Set<String> quality,JsonNode content) {}
    /**
     * 可对外引用的不可变证据元数据，不暴露对象键或预签名URL。
     * @param evidenceId 证据标识
     * @param hostId 主机
     * @param agentId 来源探针，平台来源可为空
     * @param connectionEpoch 来源连接，平台来源为零
     * @param correlationId 原请求关联
     * @param evidenceType 证据类型
     * @param source 来源标识
     * @param sha256 完整冻结对象摘要
     * @param objectSize 对象字节数
     * @param collectedAt 来源采样时刻
     * @param receivedAt Gateway或平台来源首次接收时刻
     * @param expiresAt 七天读取截止
     * @param windowStart 可选窗口起点
     * @param windowEnd 可选窗口终点
     * @param truncated 截断标记
     * @param quality 明确质量状态
     */
    public record Metadata(EntityId evidenceId,EntityId hostId,EntityId agentId,long connectionEpoch,UUID correlationId,Type evidenceType,
            String source,String sha256,int objectSize,Instant collectedAt,Instant receivedAt,Instant expiresAt,
            Instant windowStart,Instant windowEnd,boolean truncated,Set<String> quality) {}
    /**
     * 一次受控工具查询；任务结果在P06之前明确不可用。
     * @param queryType 固定工具类型
     * @param metrics 仅METRICS使用的受控查询
     * @param collection 仅进程/日志使用的批准采集
     * @param from 变更窗口起点
     * @param to 变更窗口终点
     */
    public record Query(@NotBlank String queryType,@Valid MetricTypes.Query metrics,@Valid Collect collection,Instant from,Instant to) {}
    /**
     * 工具返回明确区分可引用证据与不可用能力。
     * @param status AVAILABLE或CAPABILITY_UNAVAILABLE
     * @param reason 固定原因
     * @param evidence 已归档证据，不可用时为空
     */
    public record QueryResult(String status,String reason,Metadata evidence) {}

    /**
     * 受控来源的读取时间与权限版本。
     * @param from 可选窗口起点
     * @param to 可选窗口终点
     * @param permissionVersion 来源读取时权限版本
     */
    public record Window(Instant from,Instant to,long permissionVersion) {}
}
