package io.lisops.controlplane.metrics.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import io.lisops.contracts.EntityId;
import io.lisops.controlplane.metrics.dto.MetricPersistenceCommands.Availability;
import io.lisops.controlplane.metrics.dto.MetricPersistenceCommands.TerminalAudit;
import io.lisops.controlplane.metrics.dto.MetricPersistenceCommands.Version;
import io.lisops.controlplane.metrics.dto.MetricPersistenceRows.ReceiptRow;
import io.lisops.controlplane.metrics.entity.MetricPointEntity;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** 映射精确点及无值回执，保留数据库期限、版本 CAS、任务领取和有界清理。 */
@Mapper
public interface MetricReceiptMapper extends BaseMapper<MetricPointEntity>, MetricTransactionMapper {
    /**
     * 仅为空存储摘要绑定首次编码身份。
     * @param pointKey 精确点键
     * @param storageHash 原始内容已核对的存储编码摘要
     * @return 实际变更行数
     */
    int bindStorageHash(@Param("pointKey") String pointKey, @Param("storageHash") String storageHash);

    /**
     * 保存回执和以首次接收时间固定的三条期限。
     * @param pointKey 精确点键
     * @param received 首次数据库接收时间
     * @param ageMs 首次单调采样年龄
     * @param quality 固定首次质量文本
     * @return 实际变更行数
     */
    int insertReceipt(@Param("pointKey") String pointKey, @Param("received") Instant received, @Param("ageMs") long ageMs, @Param("quality") String quality);

    /**
     * 读取同一探针的既有采样绑定。
     * @param agentId 已绑定探针
     * @param sampleId 采样关联
     * @return 匹配的当前结果；未命中时为空列表
     */
    List<String> associationKeys(@Param("agentId") EntityId agentId, @Param("sampleId") UUID sampleId);

    /**
     * 统计单点采样关联数量以执行有界预算。
     * @param pointKey 精确点键
     * @return 数据库统计或受限函数返回的当前值
     */
    long associationCount(@Param("pointKey") String pointKey);

    /**
     * 新增同一探针的采样与精确点绑定。
     * @param agentId 已绑定探针
     * @param sampleId 采样关联
     * @param pointKey 精确点键
     * @return 实际变更行数
     */
    int insertAssociation(@Param("agentId") EntityId agentId, @Param("sampleId") UUID sampleId, @Param("pointKey") String pointKey);

    /**
     * 仅在原版本仍未决且数据库执行时刻早于硬期限时确认。
     * @param expected 精确点键、首次接收与原行版本
     * @return 实际变更行数
     */
    int confirm(@Param("expected") Version expected);

    /**
     * 同批先终结已经达到数据库硬期限的未决回执。
     * @param pointKeys 非空有界精确点键集合
     * @return 实际变更行数
     */
    int expireSnapshots(@Param("pointKeys") List<String> pointKeys);

    /**
     * 使用有界 VALUES 表逐点核对版本与硬期限后确认。
     * @param snapshots 已持有身份锁的非空版本集合
     * @return 实际变更行数
     */
    int confirmSnapshots(@Param("snapshots") List<Version> snapshots);

    /**
     * 读取整批数据库当前裁决，以点键稳定排序。
     * @param pointKeys 非空有界精确点键集合
     * @return 匹配的当前结果；未命中时为空列表
     */
    List<ReceiptRow> findSnapshots(@Param("pointKeys") List<String> pointKeys);

    /**
     * 按数据库执行时刻不可逆终结到期未决回执。
     * @param pointKey 精确点键
     * @return 实际变更行数
     */
    int expire(@Param("pointKey") String pointKey);

    /**
     * 仅以匹配版本将未决身份终结为存储冲突。
     * @param expected 精确点键、首次接收与原行版本
     * @return 实际变更行数
     */
    int rejectConflict(@Param("expected") Version expected);

    /**
     * 在硬期限内保存对账结论和有界退避。
     * @param expected 精确点键、首次接收与原行版本
     * @param reason 固定检查原因
     * @param outcome 有界存储结果
     * @param delay 退避秒数
     * @return 实际变更行数
     */
    int schedule(@Param("expected") Version expected, @Param("reason") String reason, @Param("outcome") String outcome, @Param("delay") int delay);

    /**
     * 读取精确点的无值身份及回执状态。
     * @param pointKey 精确点键
     * @return 匹配的当前结果；未命中时为空列表
     */
    List<ReceiptRow> find(@Param("pointKey") String pointKey);

    /**
     * 读取严格半开窗口内至多 100001 条无值元数据。
     * @param seriesKey 固定规范系列
     * @param from 包含的采样毫秒起点
     * @param to 不包含的采样毫秒终点
     * @return 匹配的当前结果；未命中时为空列表
     */
    List<ReceiptRow> window(@Param("seriesKey") String seriesKey, @Param("from") long from, @Param("to") long to);

    /**
     * 锁定当前应对账的未决回执并跳过其他工作者行锁。
     * @param limit 已限制为至多二百的领取量
     * @return 匹配的当前结果；未命中时为空列表
     */
    List<String> claimDue(@Param("limit") int limit);

    /**
     * 为仍未决回执占用五秒对账租约并推进版本。
     * @param pointKey 精确点键
     * @return 实际变更行数
     */
    int leaseCheck(@Param("pointKey") String pointKey);

    /**
     * 有界锁定并终结至多一千条硬期限到期身份。
     * @return 实际变更行数
     */
    int expireBatch();

    /**
     * 仅锁定终态且保护期已结束的至多一千条身份。
     * @return 匹配的当前结果；未命中时为空列表
     */
    List<ReceiptRow> cleanupCandidates();

    /**
     * 在删除已锁定点身份前显式移除其有界采样关联，不依赖数据库级联。
     * @param pointKey 本事务已锁定且保护期结束的精确点
     * @return 实际清理的关联数量
     */
    int deleteAssociations(@Param("pointKey") String pointKey);

    /**
     * 按首次接收复合身份移除对应分区回执，避免误删重建后的点。
     * @param pointKey 本事务已锁定的精确点
     * @param received 已锁定的首次接收时刻
     * @return 实际清理的回执数量
     */
    int deleteReceipt(@Param("pointKey") String pointKey, @Param("received") Instant received);

    /**
     * 同一 SQL 显式清理至多二百条过期摘要及其匹配的损失点。
     * @return 实际变更行数
     */
    int cleanupDiscardSummaries();

    /**
     * 有界清理已过期终态聚合审计。
     * @return 实际变更行数
     */
    int cleanupTerminalAudits();

    /**
     * 有界清理已过期输入拒绝审计。
     * @return 实际变更行数
     */
    int cleanupInputAudits();

    /**
     * 有界清理保留满七天的退役缓冲代际。
     * @return 实际变更行数
     */
    int cleanupRetiredGenerations();

    /**
     * 同一 SQL 显式清理至多二百条无点引用的过期系列及其可用性投影。
     * @return 实际变更行数
     */
    int cleanupSeries();

    /**
     * 调用受限函数清理旧空分区，运行账户不获得通用DDL权限。
     * @return 数据库统计或受限函数返回的当前值
     */
    int dropEmptyPartitions();

    /**
     * 读取严格半开窗口内尚未过期的不可用原因。
     * @param seriesKey 固定规范系列
     * @param from 包含的采样毫秒起点
     * @param to 不包含的采样毫秒终点
     * @return 匹配的当前结果；未命中时为空列表
     */
    List<String> unavailableReasons(@Param("seriesKey") String seriesKey, @Param("from") long from, @Param("to") long to);

    /**
     * 按采样时间单调更新可用性，同毫秒真实确认可取代不可用提示。
     * @param observation 不含指标数值的最新可用性
     * @param quality 固定质量文本
     * @return 实际变更行数
     */
    int saveAvailability(@Param("observation") Availability observation, @Param("quality") String quality);

    /**
     * 每探针每分钟聚合输入拒绝数量与摘要链。
     * @param agentId 已绑定探针
     * @param reason 固定拒绝原因
     * @param identity 无值身份链摘要
     * @return 实际变更行数
     */
    int auditInput(@Param("agentId") EntityId agentId, @Param("reason") String reason, @Param("identity") String identity);

    /**
     * 仅通过受限函数确保当前接收日分区。
     * @param receivedDate UTC首次接收日期
     * @return 数据库函数返回值
     */
    Object ensurePartition(@Param("receivedDate") LocalDate receivedDate);

    /**
     * 聚合终态身份数量与摘要链，成功后才允许清除身份墓碑。
     * @param audit 清理前的无值终态审计
     * @return 实际变更行数
     */
    int auditTerminal(@Param("audit") TerminalAudit audit);
}
