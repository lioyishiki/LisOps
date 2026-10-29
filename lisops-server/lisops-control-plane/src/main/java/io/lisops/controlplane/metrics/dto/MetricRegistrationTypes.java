package io.lisops.controlplane.metrics.dto;

import io.lisops.contracts.EntityId;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.time.Instant;

/** 保存指标批准映射和预算的数据合同。 */
public final class MetricRegistrationTypes {
    /** 工具式数据合同不能实例化。 */
    private MetricRegistrationTypes() {}

    /**
     * 登记请求，路径和设备身份只进入权限保护的登记元数据，不进入 labels。
     * @param agentId 主机下的目标探针
     * @param dimension mount 或 device
     * @param alias 稳定有限别名
     * @param canonicalTarget 规范绝对挂载或批准网络接口/聚合
     * @param deviceIdentity 真实且稳定的设备身份
     * @param filesystemBytes 测试文件系统明确容量，其余可空
     */
    public record Register(@NotNull EntityId agentId,@NotBlank String dimension,@NotBlank String alias,
                           @NotBlank String canonicalTarget,@NotBlank String deviceIdentity,Long filesystemBytes) {}

    /**
     * 已批准的不可变映射。
     * @param dimension 维度名称
     * @param alias 稳定别名
     * @param canonicalTarget 规范采集目标
     * @param deviceIdentity 登记设备身份
     * @param filesystemBytes 可选文件系统容量
     * @param registeredAt 数据库登记时刻
     */
    public record Registration(String dimension,String alias,String canonicalTarget,String deviceIdentity,Long filesystemBytes,Instant registeredAt) {}

    /**
     * 基数和未决预算快照，应用配额固定保留，不借用共享余量。
     * @param perAgentSeries 仍在保护期的探针系列
     * @param perAgentLimit 探针上限
     * @param fleetHostSeries 所有宿主系列
     * @param fleetHostLimit 宿主独立上限
     * @param appReserved 应用保留配额
     * @param vmLimit VM 总上限
     * @param pendingRows 尚未终结的身份数
     * @param pendingRowsLimit 首版未决上限
     * @param pendingBytes 含索引保守预算的未决字节数
     * @param oldestPendingAgeSeconds 最旧未决年龄，空时为零
     * @param overduePending 是否存在已越过硬期限尚未终结的元数据
     * @param newIdentityPaused 是否达到新身份背压水位
     */
    public record Budget(long perAgentSeries,int perAgentLimit,long fleetHostSeries,int fleetHostLimit,int appReserved,
                         int vmLimit,long pendingRows,int pendingRowsLimit,long pendingBytes,long oldestPendingAgeSeconds,
                         boolean overduePending,boolean newIdentityPaused) {}
}
