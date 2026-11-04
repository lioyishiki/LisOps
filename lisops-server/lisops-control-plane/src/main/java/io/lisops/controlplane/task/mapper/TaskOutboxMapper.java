package io.lisops.controlplane.task.mapper;

import io.lisops.contracts.EntityId;
import io.lisops.controlplane.task.dto.TaskPublishLease;
import io.lisops.controlplane.messaging.integration.ReliableBroker;
import java.time.Instant;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** 在数据库中领取、栅栏回写和隔离发布意图，不以临时内存保存正确性。 */
@Mapper
public interface TaskOutboxMapper {
    /**
     * 旧代际领取前隔离。
     * @param generation 当前权威代际
     * @return 本轮隔离的任务
     */
    List<EntityId> isolate(@Param("generation") String generation);
    /**
     * 领取最早一条当前代际意图。
     * @param generation 当前代际
     * @return 到期候选或空
     */
    TaskPublishLease candidate(@Param("generation") String generation);
    /**
     * 建立十五秒租约与新尝试。
     * @param lease 当前领取
     * @return 更新数
     */
    int lease(@Param("lease") TaskPublishLease lease);
    /**
     * 过期尝试只写失败历史。
     * @return 更新数
     */
    int expireAttempts();
    /**
     * 崩溃后的最后一次过期租约也必须进入持久待处置。
     * @return 本轮耗尽的任务
     */
    List<EntityId> exhausted();
    /**
     * 创建独立网络发布历史。
     * @param lease 当前租约
     * @return 插入数
     */
    int insertAttempt(@Param("lease") TaskPublishLease lease);
    /**
     * 发布前确认仍持有租约并保存实际通道坐标。
     * @param lease 当前租约
     * @param coordinates 实际坐标
     * @return 更新数
     */
    int started(@Param("lease") TaskPublishLease lease,@Param("coordinates") ReliableBroker.Coordinates coordinates);
    /**
     * 联合结果只完成当前未结束尝试。
     * @param lease 当前租约
     * @param outcome 联合结果
     * @return 更新数
     */
    int completeAttempt(@Param("lease") TaskPublishLease lease,@Param("outcome") ReliableBroker.Outcome outcome);
    /**
     * 同次未退回ACK及有效栅栏才发布成功。
     * @param lease 当前租约
     * @return 更新数
     */
    int published(@Param("lease") TaskPublishLease lease);
    /**
     * 失败退避，八次耗尽进入持久待处置。
     * @param lease 当前租约
     * @param reason 固定原因
     * @param next 重试时刻
     * @return 更新数
     */
    int postpone(@Param("lease") TaskPublishLease lease,@Param("reason") String reason,@Param("next") Instant next);
    /**
     * 人工修复后恢复原eventId的有限重试周期。
     * @param taskId 原任务
     * @param generation 当前代际
     * @return 恢复数
     */
    int resume(@Param("taskId") EntityId taskId,@Param("generation") String generation);
}
