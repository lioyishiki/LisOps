package io.lisops.controlplane.schedule.integration;

import io.lisops.controlplane.schedule.service.ScheduledPlanDispatcher;
import io.lisops.foundation.http.ApiException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** 仅唤醒事务用例；Spring提供调度生命周期，PG租约允许多控制面同时工作。 */
@Component
public class SchedulePoller {
    private static final Logger LOG=LoggerFactory.getLogger(SchedulePoller.class);
    private final ScheduledPlanDispatcher dispatcher;
    /** 注入可代理的事务合同，避免同类自调用绕过事务。 @param dispatcher 后台计划用例 */
    public SchedulePoller(ScheduledPlanDispatcher dispatcher) { this.dispatcher=dispatcher; }
    /** 每次独立处理小批计划，某事务失败不掩盖其他计划的进展。 */
    @Scheduled(fixedDelay=1000)
    public void tick() {
        dispatcher.reconcileActive();
        for (var lease:dispatcher.claim()) {
            try { dispatcher.dispatch(lease); }
            catch (ApiException denied) { LOG.warn("计划 {} 未提交，原因 {}",lease.planId(),denied.code()); }
            catch (DataAccessException unavailable) { LOG.warn("计划 {} 数据库事务未提交，将在租约到期后恢复",lease.planId()); }
        }
    }
}
