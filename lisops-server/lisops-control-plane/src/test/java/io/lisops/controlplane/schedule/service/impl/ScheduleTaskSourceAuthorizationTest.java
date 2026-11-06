package io.lisops.controlplane.schedule.service.impl;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

import io.lisops.contracts.EntityId;
import io.lisops.contracts.task.TaskStatus;
import io.lisops.controlplane.schedule.dto.ScheduleDtos;
import io.lisops.controlplane.schedule.dto.ScheduleRows;
import io.lisops.controlplane.schedule.repository.ScheduleRepository;
import io.lisops.controlplane.schedule.validation.ZonedOccurrenceResolver;
import io.lisops.controlplane.task.dto.TaskRow;
import io.lisops.controlplane.task.integration.TaskRecoveryGuard;
import io.lisops.controlplane.task.service.TaskIntentService;
import io.lisops.controlplane.task.validation.TaskCommandPolicy;
import io.lisops.foundation.http.ApiException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** 验证排队等待后的计划来源复验，不能用新审批替换原审批或沿用已撤销权限。 */
class ScheduleTaskSourceAuthorizationTest {
    private final ScheduleRepository plans=mock(ScheduleRepository.class);
    private final TaskIntentService tasks=mock(TaskIntentService.class);
    private final TaskRecoveryGuard recovery=mock(TaskRecoveryGuard.class);
    private final TaskCommandPolicy commands=mock(TaskCommandPolicy.class);
    private final ZonedOccurrenceResolver occurrences=mock(ZonedOccurrenceResolver.class);
    private final EntityId planId=new EntityId(1),owner=new EntityId(2),host=new EntityId(3),otherHost=new EntityId(4),approver=new EntityId(5);
    private final EntityId taskId=new EntityId(6),runId=new EntityId(7),approvalId=new EntityId(8);
    private final Instant scheduled=Instant.parse("2026-11-04T00:00:00Z");
    private final String hash="a".repeat(64),generation="current-generation";
    private final ScheduleDtos.Configuration configuration=new ScheduleDtos.Configuration("巡检",Set.of(host,otherHost),"id",Map.of("args",java.util.List.of()),30,
            "0 * * * * ?","Asia/Shanghai","2026a",ScheduleDtos.MisfirePolicy.SKIP,ScheduleDtos.OverlapPolicy.SKIP,ScheduleDtos.ApprovalPolicy.EACH_RUN);
    private final ScheduleTaskSourceAuthorization authorization=new ScheduleTaskSourceAuthorization(plans,tasks,recovery,commands,occurrences,
            Clock.fixed(scheduled,ZoneOffset.UTC));

    /** 只模拟事务标记，数据库锁竞争由真实PG集成测试验证。 */
    @BeforeEach void prepareTransaction() {
        TransactionSynchronizationManager.setActualTransactionActive(true);
        var plan=plan(true); when(plans.lock(planId)).thenReturn(plan); when(plans.configuration(plan)).thenReturn(configuration);
        when(plans.findRun(runId)).thenReturn(run(taskId)); when(plans.approvalForRun(runId)).thenReturn(approval(scheduled.plusSeconds(60),null));
        when(commands.snapshot("id",configuration.parameters(),30)).thenReturn(new TaskCommandPolicy.Snapshot("id",configuration.parameters(),30,1,hash,true,true));
    }
    /** 不把测试事务标记泄漏到其他用例。 */
    @AfterEach void clearTransaction() { TransactionSynchronizationManager.clear(); }

    /** 每次派发复验全部配置主机，逐次消耗的原审批仅对它绑定的UTC有效。 */
    @Test void validOriginalApprovalRechecksBothPrincipalsAndEveryHost() {
        authorization.requireDispatch(task());
        verify(tasks).requireOwner(owner,configuration.hostIds(),generation);
        verify(tasks).requireApprover(approver,configuration.hostIds(),generation);
        verify(plans).approvalForRun(runId); verify(plans,never()).approval(any(),any());
    }
    /** 等于过期时刻已经失效，排队期间原审批过期不能换成另一个新批准。 */
    @Test void expiryAtDispatchTimeRejectsOriginalApproval() {
        when(plans.approvalForRun(runId)).thenReturn(approval(scheduled,null));
        assertThatThrownBy(() -> authorization.requireDispatch(task())).isInstanceOf(ApiException.class).hasMessageContaining("失效");
        verifyNoInteractions(tasks);
    }
    /** 计划停用和原许可撤销均使尚未开始的派发失败。 */
    @Test void disabledPlanAndRevokedApprovalCannotDispatch() {
        when(plans.lock(planId)).thenReturn(plan(false));
        assertThatThrownBy(() -> authorization.requireDispatch(task())).isInstanceOf(ApiException.class);
        when(plans.lock(planId)).thenReturn(plan(true));
        when(plans.approvalForRun(runId)).thenReturn(approval(scheduled.plusSeconds(60),scheduled.minusSeconds(1)));
        assertThatThrownBy(() -> authorization.requireDispatch(task())).isInstanceOf(ApiException.class);
        verifyNoInteractions(tasks);
    }
    /** 另一个任务的同计划触发不能成为当前任务的来源。 */
    @Test void mismatchedTaskSourceRejectsBeforePermissions() {
        when(plans.findRun(runId)).thenReturn(run(new EntityId(99)));
        assertThatThrownBy(() -> authorization.requireDispatch(task())).isInstanceOf(ApiException.class);
        verifyNoInteractions(tasks);
    }
    /** 创建后的撤权仍需传回任务事务，不把过去的权限快照当执行许可。 */
    @Test void revokedOwnerCannotUseQueuedApproval() {
        doThrow(new ApiException("TASK_OWNER_FORBIDDEN","主机权限已撤销",HttpStatus.FORBIDDEN))
                .when(tasks).requireOwner(owner,configuration.hostIds(),generation);
        assertThatThrownBy(() -> authorization.requireDispatch(task())).isInstanceOf(ApiException.class).hasMessageContaining("撤销");
        verify(tasks,never()).requireApprover(any(),any(),any());
    }
    /** 没有任务事务不能靠单独调用检查结果绕过计划锁。 */
    @Test void dispatchRequiresTheCallerTransaction() {
        TransactionSynchronizationManager.clear();
        assertThatThrownBy(() -> authorization.requireDispatch(task())).isInstanceOf(IllegalStateException.class);
        verifyNoInteractions(recovery);
    }
    /** 固定真实来源投影，避免空值模拟跳过关联条件。 */
    private TaskRow task() {
        return new TaskRow(taskId,host,owner,"id","{\"args\":[]}",TaskStatus.QUEUED,1,0,30,hash,generation,null,false,null,false,false,
                scheduled,scheduled,planId,0L,runId,scheduled,null,null,null,0,true,false,null,null);
    }
    /** 版本和命令目录属于原计划固定快照。 */
    private ScheduleRows.Plan plan(boolean enabled) {
        return new ScheduleRows.Plan(planId,owner,"{}",0,hash,1,hash,generation,enabled,scheduled,null,null,null,1,scheduled,scheduled);
    }
    /** 触发关联必须指向当前任务，不能仅凭相同host或UTC放行。 */
    private ScheduleRows.Run run(EntityId boundTask) {
        return new ScheduleRows.Run(runId,planId,0,host,scheduled,scheduled,"CREATED","APPROVED_TRIGGER",boundTask,0,hash,generation);
    }
    /** 原逐次审批已消费，仍需在真实派发时刻复验窗口与撤销状态。 */
    private ScheduleRows.Approval approval(Instant expiresAt,Instant revokedAt) {
        return new ScheduleRows.Approval(approvalId,planId,0,hash,"EACH_RUN",approver,generation,scheduled.minusSeconds(60),
                scheduled.plusSeconds(120),expiresAt,scheduled,scheduled.minusSeconds(1),revokedAt);
    }
}
