package io.lisops.controlplane.schedule.service.impl;

import io.lisops.controlplane.schedule.dto.ScheduleRows;
import io.lisops.controlplane.schedule.repository.ScheduleRepository;
import io.lisops.controlplane.schedule.validation.ZonedOccurrenceResolver;
import io.lisops.controlplane.task.dto.TaskRow;
import io.lisops.controlplane.task.integration.TaskRecoveryGuard;
import io.lisops.controlplane.task.service.TaskIntentService;
import io.lisops.controlplane.task.service.TaskSourceAuthorization;
import io.lisops.controlplane.task.validation.TaskCommandPolicy;
import io.lisops.foundation.http.ApiException;
import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** 队列等待不会冻结授权：真正派发前沿原触发和原审批再次核验计划与有限许可。 */
@Service
public class ScheduleTaskSourceAuthorization implements TaskSourceAuthorization {
    private final ScheduleRepository plans;
    private final TaskIntentService tasks;
    private final TaskRecoveryGuard recovery;
    private final TaskCommandPolicy commands;
    private final ZonedOccurrenceResolver occurrences;
    private final Clock clock;

    /**
     * 注入现有任务、恢复和时区合同，不建立另一套派发通道。
     * 构造注入例外于四参数限制：显式列出独立事务参与者，避免为参数数量创建无业务职责的包装；
     * 出现第二个来源策略时，重新评估是否可提炼共同授权职责。
     */
    public ScheduleTaskSourceAuthorization(ScheduleRepository plans,TaskIntentService tasks,TaskRecoveryGuard recovery,
            TaskCommandPolicy commands,ZonedOccurrenceResolver occurrences,Clock clock) {
        this.plans=plans; this.tasks=tasks; this.recovery=recovery; this.commands=commands; this.occurrences=occurrences; this.clock=clock;
    }
    /**
     * 加入任务派发事务持有计划行锁，改版和停用不能越过已校验的来源边界。
     * @param task 数据库读取的真实任务，不信任队列传入的来源
     */
    @Override public void requireDispatch(TaskRow task) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) throw new IllegalStateException("定时来源复验必须在任务事务内执行");
        recovery.requireCurrent(task.recoveryGeneration());
        var plan=plans.lock(task.sourcePlanId()); var run=plans.findRun(task.sourceRunId());
        requireSource(task,plan,run);
        var configuration=plans.configuration(plan); occurrences.requireVersion(configuration);
        var command=commands.snapshot(configuration.commandId(),configuration.parameters(),configuration.timeoutSeconds());
        if (command.catalogVersion()!=plan.catalogVersion() || !command.commandHash().equals(task.commandHash())
                || !command.commandHash().equals(plan.commandHash()) || !command.commandId().equals(task.commandId())
                || command.timeoutSeconds()!=task.timeoutSeconds() || !command.readOnly() || !command.safeRetry()) throw denied();
        var approval=plans.approvalForRun(run.id()); requireApproval(plan,run,approval,clock.instant());
        tasks.requireOwner(plan.ownerId(),configuration.hostIds(),plan.recoveryGeneration());
        tasks.requireApprover(approval.approvedBy(),configuration.hostIds(),approval.generation());
        recovery.requireCurrent(task.recoveryGeneration());
    }
    /** 不可变来源同时绑定计划、版本、主机、owner、任务和原始UTC。 */
    private void requireSource(TaskRow task,ScheduleRows.Plan plan,ScheduleRows.Run run) {
        if (!plan.enabled() || !Objects.equals(plan.version(),task.sourcePlanVersion()) || run==null || !run.outcome().equals("CREATED")
                || !run.planId().equals(plan.id()) || run.planVersion()!=plan.version() || !run.hostId().equals(task.hostId())
                || !Objects.equals(run.taskId(),task.id()) || !run.scheduledAtUtc().equals(task.scheduledAtUtc())
                || !plan.ownerId().equals(task.ownerId()) || !run.planHash().equals(plan.planHash())
                || !run.recoveryGeneration().equals(task.recoveryGeneration()) || !plan.recoveryGeneration().equals(task.recoveryGeneration())
                || !plans.configuration(plan).hostIds().contains(task.hostId())) throw denied();
    }
    /** 原逐次批准已消耗仅对原run有效，窗口批准也不能越过真实派发时刻的有效期。 */
    private void requireApproval(ScheduleRows.Plan plan,ScheduleRows.Run run,ScheduleRows.Approval approval,Instant now) {
        if (approval==null || approval.revokedAt()!=null || approval.planVersion()!=plan.version()
                || !approval.planId().equals(plan.id()) || !approval.planHash().equals(plan.planHash())
                || !approval.generation().equals(plan.recoveryGeneration()) || approval.approvedBy().equals(plan.ownerId())
                || now.isBefore(approval.windowStart()) || !now.isBefore(approval.windowEnd()) || !now.isBefore(approval.expiresAt())
                || run.scheduledAtUtc().isBefore(approval.windowStart()) || !run.scheduledAtUtc().isBefore(approval.windowEnd())) throw denied();
        if (approval.policy().equals("EACH_RUN") && (approval.consumedAt()==null || !run.scheduledAtUtc().equals(approval.scheduledAtUtc()))) throw denied();
    }
    /** 固定拒绝只保留来源标识，不泄露审批或参数原文。 @return 派发来源失效异常 */
    private ApiException denied() {
        return new ApiException("SCHEDULE_SOURCE_INVALID","定时任务的原计划、审批或许可窗口已经失效",HttpStatus.CONFLICT);
    }
}
