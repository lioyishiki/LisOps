package io.lisops.controlplane.metrics.service;

import io.lisops.contracts.EntityId;
import io.lisops.controlplane.metrics.dto.MetricPointTypes;
import io.lisops.controlplane.metrics.dto.MetricRegistrationTypes.Budget;
import io.lisops.controlplane.metrics.dto.MetricRegistrationTypes.Register;
import io.lisops.controlplane.metrics.dto.MetricRegistrationTypes.Registration;
import io.lisops.foundation.metrics.MetricTypes;
import java.util.List;

/** 定义有限采集映射、系列保护和预算登记的调用合同，执行与事务由实现承担。 */
public interface MetricDimensionRegistry {

    /**
     * 返回当前主机绑定探针的有限映射。
     * @param hostId 授权主机
     * @param agentId 当前探针
     * @return 已批准映射，空表示尚未允许维度采集
     */
    List<Registration> registrations(EntityId hostId,EntityId agentId);

    /**
     * 验证目录、身份及明确登记，拒绝未知别名。
     * @param hostId 授权主机
     * @param agentId 明确探针
     * @param series 固定指标和维度
     */
    void requireRegistered(EntityId hostId,EntityId agentId,MetricTypes.Series series);

    /**
     * 登记不可变映射并预留实际新增系列，同一事务防止多实例超配。
     * @param hostId 当前授权主机
     * @param request 经过边界约束的登记
     * @return 新建或相同内容重放的映射
     */
    Registration register(EntityId hostId,Register request);

    /**
     * 在已经持有预算互斥锁的短事务中登记或延长系列保护，不删除旧身份成本。
     * @param hostId 可信主机
     * @param agentId 可信探针
     * @param series 目录固定系列
     * @return 规范系列键
     */
    MetricPointTypes.SeriesKey reserveSeries(EntityId hostId,EntityId agentId,MetricTypes.Series series);

    /**
     * 读取当前实际系列和未决数量，停止水位为冻结的百分之八十五。
     * @param hostId 授权主机，仅用于身份归属
     * @param agentId 明确探针
     * @return 预算快照
     */
    Budget budget(EntityId hostId,EntityId agentId);

    /** 以统一事务锁串行化主机系列与未决预留，避免多实例各自低估配额。 */
    void lockBudget();
}
