package io.lisops.controlplane.metrics.mapper;

import io.lisops.contracts.EntityId;
import io.lisops.controlplane.metrics.dto.MetricPersistenceRows.BudgetRow;
import io.lisops.controlplane.metrics.dto.MetricPointTypes;
import io.lisops.controlplane.metrics.dto.MetricRegistrationTypes.Register;
import io.lisops.controlplane.metrics.dto.MetricRegistrationTypes.Registration;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** 持久化显式维度映射、系列保护期与真实基数预算，服务继续执行配额规则。 */
@Mapper
public interface MetricDimensionMapper extends MetricTransactionMapper {
    /**
     * 读取当前主机探针的已批准映射。
     * @param hostId 已授权主机
     * @param agentId 已绑定探针
     * @return 匹配的当前结果；未命中时为空列表
     */
    List<Registration> registrations(@Param("hostId") EntityId hostId, @Param("agentId") EntityId agentId);

    /**
     * 检查单个维度别名是否已批准。
     * @param hostId 已授权主机
     * @param agentId 已绑定探针
     * @param dimension 目录维度
     * @param alias 已登记别名
     * @return 数据库统计或受限函数返回的当前值
     */
    int countRegistration(@Param("hostId") EntityId hostId, @Param("agentId") EntityId agentId, @Param("dimension") String dimension, @Param("alias") String alias);

    /**
     * 保存不可变采集映射，数据库生成登记时刻。
     * @param hostId 已授权主机
     * @param request 已验证登记输入
     * @return 实际变更行数
     */
    int insertRegistration(@Param("hostId") EntityId hostId, @Param("request") Register request);

    /**
     * 核对系列键既有规范标签。
     * @param seriesKey 规范系列键
     * @return 匹配的当前结果；未命中时为空列表
     */
    List<String> seriesLabels(@Param("seriesKey") String seriesKey);

    /**
     * 首次登记或单调延长既有系列保护时间。
     * @param canonical 规范系列身份
     * @param hostId 已授权主机
     * @param agentId 已绑定探针
     * @param metric 固定指标编码
     * @return 实际变更行数
     */
    int reserveSeries(@Param("canonical") MetricPointTypes.SeriesKey canonical, @Param("hostId") EntityId hostId, @Param("agentId") EntityId agentId, @Param("metric") String metric);

    /**
     * 读取真实系列基数及未决资源成本。
     * @param agentId 已绑定探针
     * @return 类型化查询投影；单行查询未命中时为 null
     */
    BudgetRow budget(@Param("agentId") EntityId agentId);

    /**
     * 串行化系列与未决身份预算预留。
     * @return 数据库函数返回值
     */
    Object lockBudget();
}
