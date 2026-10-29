package io.lisops.controlplane.metrics.mapper;

import io.lisops.contracts.EntityId;
import io.lisops.controlplane.metrics.dto.MetricPersistenceRows.GenerationRow;
import io.lisops.foundation.metrics.MetricTypes;
import java.util.List;
import java.util.UUID;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** 持久化无值丢弃摘要、精确点关联和单调缓冲损失代际。 */
@Mapper
public interface MetricDiscardMapper extends MetricTransactionMapper {
    /**
     * 串行化同一探针的损失代际和摘要写入。
     * @param agentId 已绑定探针
     * @return 匹配的当前结果；未命中时为空列表
     */
    List<EntityId> lockAgent(@Param("agentId") EntityId agentId);

    /**
     * 读取同代际序号既有内容摘要。
     * @param agentId 已绑定探针
     * @param generation 缓冲代际
     * @param sequence 损失序号
     * @return 匹配的当前结果；未命中时为空列表
     */
    List<String> summaryHashes(@Param("agentId") EntityId agentId, @Param("generation") UUID generation, @Param("sequence") long sequence);

    /**
     * 统计仍处于保护期的损失摘要。
     * @param agentId 已绑定探针
     * @return 数据库统计或受限函数返回的当前值
     */
    long summaryCount(@Param("agentId") EntityId agentId);

    /**
     * 仅保存无值损失事实及不完整性。
     * @param agentId 已绑定探针
     * @param summary 已验证损失摘要
     * @param hash 规范内容摘要
     * @return 实际变更行数
     */
    int insertSummary(@Param("agentId") EntityId agentId, @Param("summary") MetricTypes.LossSummary summary, @Param("hash") String hash);

    /**
     * 保存损失清单的精确采样和点摘要关联。
     * @param agentId 已绑定探针
     * @param summary 摘要代际和序号
     * @param point 无值精确关联
     * @return 实际变更行数
     */
    int insertPoint(@Param("agentId") EntityId agentId, @Param("summary") MetricTypes.LossSummary summary, @Param("point") MetricTypes.LostPoint point);

    /**
     * 锁定探针当前缓冲代际和末次序号。
     * @param agentId 已绑定探针
     * @return 类型化查询投影；单行查询未命中时为 null
     */
    GenerationRow lockGeneration(@Param("agentId") EntityId agentId);

    /**
     * 检查候选缓冲代际是否已经退役。
     * @param agentId 已绑定探针
     * @param generation 候选新代际
     * @return 数据库统计或受限函数返回的当前值
     */
    int retiredCount(@Param("agentId") EntityId agentId, @Param("generation") UUID generation);

    /**
     * 统计仍保留的退役缓冲代际。
     * @param agentId 已绑定探针
     * @return 数据库统计或受限函数返回的当前值
     */
    long retiredGenerationCount(@Param("agentId") EntityId agentId);

    /**
     * 幂等保留旧代际以阻止回退。
     * @param agentId 已绑定探针
     * @param generation 旧缓冲代际
     * @return 实际变更行数
     */
    int retireGeneration(@Param("agentId") EntityId agentId, @Param("generation") UUID generation);

    /**
     * 保存已验证的单调损失序号。
     * @param agentId 已绑定探针
     * @param summary 新提交代际和序号
     * @return 实际变更行数
     */
    int advanceGeneration(@Param("agentId") EntityId agentId, @Param("summary") MetricTypes.LossSummary summary);

    /**
     * 读取当前探针采样已绑定的点。
     * @param agentId 已绑定探针
     * @param sampleId 采样关联
     * @return 匹配的当前结果；未命中时为空列表
     */
    List<String> associationKeys(@Param("agentId") EntityId agentId, @Param("sampleId") UUID sampleId);

    /**
     * 读取已知点的真实探针归属。
     * @param pointKey 精确点摘要
     * @return 匹配的当前结果；未命中时为空列表
     */
    List<EntityId> pointOwners(@Param("pointKey") String pointKey);
}
