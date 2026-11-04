package io.lisops.controlplane.schedule.mapper;

import io.lisops.contracts.EntityId;
import io.lisops.controlplane.schedule.dto.ScheduleRows;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** 参数化映射PG租约、唯一触发和活动占位，所有写入加入业务调用方事务。 */
@Mapper
public interface ScheduleMapper {
    /** 首个节点固定集群tzdb版本，后续节点不能自动覆盖。 */
    int installTzdb(@Param("version") String version);
    /** 读取共享PG中的集群版本，防不同JVM同时解释同一个计划。 */
    String clusterTzdb();
    /** 读取当前可见主机集合完整覆盖的计划。 */
    List<ScheduleRows.Plan> visible(@Param("hosts") Set<EntityId> hosts);
    /** 锁定当前行以串行化改版、审批和触发。 */
    ScheduleRows.Plan lock(@Param("id") EntityId id);
    /** 读取计划，不因软删除丢失历史触发查询。 */
    ScheduleRows.Plan find(@Param("id") EntityId id);
    /** 插入默认禁用的计划。 */
    int insert(ScheduleRows.Write write);
    /** 仅CAS版本成功才保存新配置，并失效旧租约。 */
    int update(ScheduleRows.Write write);
    /** 不可变保存每个配置版本。 */
    int revision(ScheduleRows.Write write);
    /** 启停递增栅栏，使已领取者不能继续创建执行。 */
    int enabled(@Param("id") EntityId id,@Param("request") io.lisops.controlplane.schedule.dto.ScheduleDtos.Enable request,@Param("next") Instant next);
    /** 删除只禁止后续触发，不删除历史或运行中的任务。 */
    int delete(@Param("id") EntityId id,@Param("version") long version);
    /** 改版、停用或删除撤销旧许可。 */
    int revoke(@Param("id") EntityId id);
    /** 插入不可扩张的有限审批。 */
    int approve(ScheduleRows.Approval approval);
    /** 查询某版本全部审批以显示消耗和撤销状态。 */
    List<ScheduleRows.Approval> approvals(@Param("id") EntityId id);
    /** 在事务内锁定匹配的有效审批。 */
    ScheduleRows.Approval approval(@Param("plan") ScheduleRows.Plan plan,@Param("scheduled") Instant scheduled);
    /** 逐次审批一次性消耗；窗口审批保持有限多次许可。 */
    int consume(@Param("id") EntityId id);
    /** 当前代际过滤后以SKIP LOCKED领取至多100个计划，租约固定三十秒。 */
    List<ScheduleRows.Plan> claim(ScheduleRows.Claim claim);
    /** 提交前锁定并核验代际、版本、租约及栅栏。 */
    ScheduleRows.Plan lockLease(ScheduleRows.Lease lease);
    /** 水位、裁决和任务/outbox同事务推进，旧栅栏不能提交。 */
    int advance(@Param("lease") ScheduleRows.Lease lease,@Param("next") Instant next,@Param("reason") String reason);
    /** 旧代际只保留隔离原因，绝不给原意图换代际。 */
    int isolate(@Param("generation") String generation);
    /** 确认解析或目录失效后隔离原计划，并使旧租约不可提交。 */
    int quarantine(@Param("lease") ScheduleRows.Lease lease,@Param("reason") String reason);
    /** 当前代际有界扫描活动占位，未知执行继续保留。 */
    List<ScheduleRows.Active> activeBatch(@Param("generation") String generation);
    /** 插入唯一触发决策，版本不是去重键的一部分。 */
    int run(ScheduleRows.Run run);
    /** 触发任务完成原子创建后才关联来源。 */
    int attachTask(@Param("runId") EntityId runId,@Param("taskId") EntityId taskId,@Param("approvalId") EntityId approvalId);
    /** 派发前按不可变来源读取原触发，不能信任队列自报计划版本。 */
    ScheduleRows.Run findRun(@Param("id") EntityId id);
    /** 已消耗的逐次批准仍可解释原任务，但不能转给另一触发。 */
    ScheduleRows.Approval approvalForRun(@Param("id") EntityId id);
    /** 每计划主机的活动占位最多一个。 */
    int reserve(ScheduleRows.Active active);
    /** 查询活动占位，释放由可信终止证明裁决。 */
    ScheduleRows.Active active(@Param("planId") EntityId planId,@Param("hostId") EntityId hostId);
    /** 以原任务条件释放占位，迟到回执不能误删新占位。 */
    int release(ScheduleRows.Active active);
    /** 获取有界触发历史。 */
    List<ScheduleRows.Run> runs(@Param("id") EntityId id,@Param("offset") int offset,@Param("size") int size);
    /** 分页计数独立于任务执行主状态。 */
    long countRuns(@Param("id") EntityId id);
}
