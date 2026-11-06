package io.lisops.controlplane.schedule.service;

import io.lisops.controlplane.schedule.dto.ScheduleRows;
import java.util.List;

/** 后台调度合同复用任务服务，只以数据库租约建立执行意图。 */
public interface ScheduledPlanDispatcher {
    /** 外部恢复guard通过后领取有界到期计划。 @return 已领取的原版本和栅栏 */
    List<ScheduleRows.Lease> claim();
    /** 在独立事务核验租约并创建至多一次当前触发。 @param lease 原领取上下文 */
    void dispatch(ScheduleRows.Lease lease);
    /** 可信终态后有界释放活动占位，未知结果继续保留。 */
    void reconcileActive();
}
