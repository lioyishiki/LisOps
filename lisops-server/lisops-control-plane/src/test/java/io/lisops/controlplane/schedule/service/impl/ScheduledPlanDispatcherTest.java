package io.lisops.controlplane.schedule.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import io.lisops.contracts.EntityId;
import io.lisops.controlplane.audit.service.AuditWriter;
import io.lisops.controlplane.schedule.dto.ScheduleDtos;
import io.lisops.controlplane.schedule.dto.ScheduleRows;
import io.lisops.controlplane.schedule.repository.ScheduleRepository;
import io.lisops.controlplane.schedule.validation.QuartzSixFieldValidator;
import io.lisops.controlplane.schedule.validation.ZonedOccurrenceResolver;
import io.lisops.controlplane.task.dto.TaskDtos;
import io.lisops.controlplane.task.integration.TaskRecoveryGuard;
import io.lisops.controlplane.task.service.TaskIntentService;
import io.lisops.controlplane.task.validation.TaskCommandPolicy;
import io.lisops.foundation.http.ApiException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;

/** 检验调度决策的安全边界；真实PG竞争另由阶段验收覆盖。 */
class ScheduledPlanDispatcherTest {
    private final ScheduleRepository plans=mock(ScheduleRepository.class);
    private final TaskRecoveryGuard recovery=mock(TaskRecoveryGuard.class);
    private final TaskCommandPolicy commands=mock(TaskCommandPolicy.class);
    private final TaskIntentService tasks=mock(TaskIntentService.class);
    private final AuditWriter audit=mock(AuditWriter.class);
    private final ZonedOccurrenceResolver occurrences=new ZonedOccurrenceResolver(new QuartzSixFieldValidator());
    private final EntityId planId=new EntityId(1),owner=new EntityId(2),host=new EntityId(3),approver=new EntityId(4);
    private final String generation="current-generation",hash="a".repeat(64);
    private final Instant scheduled=Instant.parse("2026-11-04T00:00:00Z");

    /** 租约已被停用、删除、改版或接管失效时，不创建任何触发或任务。 */
    @Test void staleFenceCannotWrite() {
        dispatcher(scheduled).dispatch(lease());
        verify(plans,never()).run(any()); verify(tasks,never()).createScheduled(any());
    }
    /** 十五分钟包含等号边界，超出一秒必须跳过且不创建执行任务。 */
    @ParameterizedTest @CsvSource({"899,CREATED","900,CREATED","901,SKIPPED_MISFIRE"})
    void catchupHasAnInclusiveFifteenMinuteBoundary(long delay,String outcome) {
        var plan=prepare(scheduled.plusSeconds(delay),ScheduleDtos.MisfirePolicy.FIRE_ONCE_NOW);
        dispatcher(scheduled.plusSeconds(delay)).dispatch(lease());
        var captured=ArgumentCaptor.forClass(ScheduleRows.Run.class); verify(plans).run(captured.capture());
        assertThat(captured.getValue().outcome()).isEqualTo(outcome);
        assertThat(captured.getValue().scheduledAtUtc()).isEqualTo(scheduled);
        if (outcome.equals("CREATED")) verify(tasks).createScheduled(any());
        else verify(tasks,never()).createScheduled(any());
        verify(plans).advance(eq(lease()),eq(scheduled.plusSeconds(3600)),isNull());
    }
    /** 默认SKIP即使处于十五分钟内也不能自动补跑。 */
    @Test void skipPolicyDoesNotCatchUp() {
        prepare(scheduled.plusSeconds(60),ScheduleDtos.MisfirePolicy.SKIP);
        dispatcher(scheduled.plusSeconds(60)).dispatch(lease());
        verify(tasks,never()).createScheduled(any());
    }
    /** 权限撤销保留阻断事实，绝不能借后台调度身份继续创建任务。 */
    @Test void revokedOwnerRecordsBlockedWithoutATask() {
        prepare(scheduled,ScheduleDtos.MisfirePolicy.SKIP);
        doThrow(new ApiException("TASK_OWNER_FORBIDDEN","已撤权",HttpStatus.FORBIDDEN))
                .when(tasks).requireOwner(owner,Set.of(host),generation);
        dispatcher(scheduled).dispatch(lease());
        var captured=ArgumentCaptor.forClass(ScheduleRows.Run.class); verify(plans).run(captured.capture());
        assertThat(captured.getValue().outcome()).isEqualTo("BLOCKED");
        verify(tasks,never()).createScheduled(any()); verify(plans,never()).consume(any());
    }
    /** 结果未知时保留活动占位；超时状态本身不是终止证明。 */
    @Test void unknownExecutionBlocksOverlap() {
        prepare(scheduled,ScheduleDtos.MisfirePolicy.SKIP);
        var active=new ScheduleRows.Active(planId,host,new EntityId(8),new EntityId(9));
        when(plans.active(planId,host)).thenReturn(active);
        when(tasks.executionReleased(active.taskId())).thenReturn(false);
        dispatcher(scheduled).dispatch(lease());
        verify(plans,never()).release(active); verify(tasks,never()).createScheduled(any());
        var captured=ArgumentCaptor.forClass(ScheduleRows.Run.class); verify(plans).run(captured.capture());
        assertThat(captured.getValue().outcome()).isEqualTo("SKIPPED_OVERLAP");
    }
    /** 已有同UTC触发，包括旧版本记录时，唯一约束结果阻止新建任务。 */
    @Test void existingUtcDecisionDoesNotCreateAnotherTask() {
        prepare(scheduled,ScheduleDtos.MisfirePolicy.SKIP); when(plans.run(any())).thenReturn(false);
        dispatcher(scheduled).dispatch(lease()); verify(tasks,never()).createScheduled(any());
    }
    /** 准备一个真实解析器可解释的小时巡检及有限审批。 */
    private ScheduleRows.Plan prepare(Instant now,ScheduleDtos.MisfirePolicy policy) {
        var configuration=new ScheduleDtos.Configuration("巡检",Set.of(host),"id",Map.of(),30,"0 0 * * * ?",
                "Asia/Shanghai",occurrences.tzdbVersion("Asia/Shanghai"),policy,ScheduleDtos.OverlapPolicy.SKIP,ScheduleDtos.ApprovalPolicy.EACH_RUN);
        var plan=new ScheduleRows.Plan(planId,owner,"{}",0,hash,1,hash,generation,true,scheduled,null,"instance",now.plusSeconds(30),1,scheduled,scheduled);
        when(plans.lockLease(lease())).thenReturn(plan); when(plans.configuration(plan)).thenReturn(configuration);
        when(plans.nextIdentity()).thenReturn(new EntityId(5)); when(plans.run(any())).thenReturn(true);
        when(commands.snapshot("id",Map.of(),30)).thenReturn(new TaskCommandPolicy.Snapshot("id",Map.of(),30,1,hash,true,true));
        var approval=new ScheduleRows.Approval(new EntityId(6),planId,0,hash,"EACH_RUN",approver,generation,
                scheduled.minusSeconds(3600),scheduled.plusSeconds(3600),scheduled.plusSeconds(3600),scheduled,null,null);
        when(plans.approval(plan,scheduled)).thenReturn(approval);
        var task=mock(TaskDtos.TaskView.class); when(task.id()).thenReturn(new EntityId(7));
        when(tasks.createScheduled(any())).thenReturn(task);
        return plan;
    }
    /** 固定clock保证回放不依赖测试机器时区或执行速度。 */
    private ScheduledPlanDispatcherImpl dispatcher(Instant now) {
        return new ScheduledPlanDispatcherImpl(plans,recovery,commands,tasks,occurrences,audit,Clock.fixed(now,ZoneOffset.UTC));
    }
    /** 所有测试使用同一个精确版本和栅栏，不能借改版本换去重键。 */
    private ScheduleRows.Lease lease() { return new ScheduleRows.Lease(planId,0,generation,"instance",1); }
}
