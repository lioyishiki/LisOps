package io.lisops.controlplane.schedule.service.impl;

import io.lisops.controlplane.audit.service.AuditWriter;
import io.lisops.controlplane.schedule.dto.ScheduleDtos;
import io.lisops.controlplane.schedule.dto.ScheduleRows;
import io.lisops.controlplane.schedule.repository.ScheduleRepository;
import io.lisops.controlplane.schedule.service.ScheduledPlanDispatcher;
import io.lisops.controlplane.schedule.validation.ZonedOccurrenceResolver;
import io.lisops.controlplane.task.dto.ScheduledTaskIntent;
import io.lisops.controlplane.task.validation.TaskCommandPolicy;
import io.lisops.controlplane.task.service.TaskIntentService;
import io.lisops.controlplane.task.integration.TaskRecoveryGuard;
import io.lisops.foundation.http.ApiException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 每个计划事务至多处理十一台显式主机，触发、任务、活动占位和outbox共同提交。 */
@Service
public class ScheduledPlanDispatcherImpl implements ScheduledPlanDispatcher {
    private final ScheduleRepository plans;
    private final TaskRecoveryGuard recovery;
    private final TaskCommandPolicy commands;
    private final TaskIntentService tasks;
    private final ZonedOccurrenceResolver occurrences;
    private final AuditWriter audit;
    private final Clock clock;
    private final String leaseOwner=UUID.randomUUID().toString();

    /**
     * 注入真实事务参与者，执行仍由既有任务Worker承担。
     * 构造注入例外于四参数限制：不为参数数量增加无业务职责的依赖容器；
     * 新增第二种调度策略时重新评估拆分事务协调与触发授权。
     */
    public ScheduledPlanDispatcherImpl(ScheduleRepository plans,TaskRecoveryGuard recovery,TaskCommandPolicy commands,
            TaskIntentService tasks,ZonedOccurrenceResolver occurrences,AuditWriter audit,Clock clock) {
        this.plans=plans; this.recovery=recovery; this.commands=commands; this.tasks=tasks;
        this.occurrences=occurrences; this.audit=audit; this.clock=clock;
    }
    /** 小批领取避免本实例串行事务占满三十秒租约；PG仍是唯一锁权威。 */
    @Override @Transactional
    public List<ScheduleRows.Lease> claim() {
        String generation=recovery.currentGeneration(); plans.requireClusterTzdb(occurrences.tzdbVersion("UTC")); plans.isolate(generation);
        var leases=plans.claim(new ScheduleRows.Claim(generation,leaseOwner,8)).stream()
                .map(plan -> new ScheduleRows.Lease(plan.id(),plan.version(),plan.recoveryGeneration(),plan.leaseOwner(),plan.fencingToken())).toList();
        recovery.requireCurrent(generation); return leases;
    }
    /** 行锁保护配置与批准，最后再验外部闸门及租约才允许整个事务提交。 */
    @Override @Transactional
    public void dispatch(ScheduleRows.Lease lease) {
        recovery.requireCurrent(lease.generation()); var plan=plans.lockLease(lease);
        if (plan==null) return;
        var configuration=plans.configuration(plan); Instant now=clock.instant();
        ZonedOccurrenceResolver.DueSummary due;
        try { due=occurrences.due(configuration,plan.nextFireAt(),now); }
        catch (ApiException invalid) { quarantine(lease,plan,invalid.code()); return; }
        if (due.count()==0) { plans.advance(lease,due.nextFireAt(),null); return; }
        var decision=decision(configuration,due,now);
        var approval=plans.approval(plan,due.latestDue());
        String blocked=authorizationFailure(plan,configuration,approval,now);
        if (blocked!=null) decision=new Decision(ScheduleDtos.RunOutcome.BLOCKED,blocked,due.count());
        boolean created=createRuns(new Trigger(plan,configuration,due,decision,now,approval));
        if (created) plans.consume(approval);
        recovery.requireCurrent(lease.generation());
        plans.advance(lease,due.nextFireAt(),blocked);
        audit.event(plan.ownerId().toString(),"schedule:advance",plan.id()+"/"+plan.fencingToken(),"SUCCESS");
    }
    /** 旧备份或关闭闸门不能清空未知执行占位；已确认结束的当前任务可幂等释放。 */
    @Override @Transactional
    public void reconcileActive() {
        String generation=recovery.currentGeneration();
        for (var active:plans.activeBatch(generation)) if (tasks.executionReleased(active.taskId())) plans.release(active);
        recovery.requireCurrent(generation);
    }
    /** 解析失败明确停止计划，保留原始配置和审批，不在每秒轮询中热重试。 */
    private void quarantine(ScheduleRows.Lease lease,ScheduleRows.Plan plan,String reason) {
        recovery.requireCurrent(lease.generation()); plans.quarantine(lease,reason);
        audit.event(plan.ownerId().toString(),"schedule:quarantine",plan.id().toString(),"DENIED");
    }
    /** 调度轮询允许两秒正常唤醒误差；其余遗漏只按明确的十五分钟策略补一次。 */
    private Decision decision(ScheduleDtos.Configuration configuration,ZonedOccurrenceResolver.DueSummary due,Instant now) {
        boolean timely=Duration.between(due.latestDue(),now).compareTo(Duration.ofSeconds(2))<=0;
        boolean boundedCatchup=configuration.misfirePolicy()==ScheduleDtos.MisfirePolicy.FIRE_ONCE_NOW
                && !due.latestDue().isBefore(now.minus(Duration.ofMinutes(15)));
        return timely || boundedCatchup?new Decision(ScheduleDtos.RunOutcome.CREATED,"APPROVED_TRIGGER",due.count()-1)
                :new Decision(ScheduleDtos.RunOutcome.SKIPPED_MISFIRE,"MISFIRE_SKIPPED",due.count());
    }
    /** 只有可恢复的业务拒绝转为BLOCKED；数据库和编码错误不能伪装成跳过成功。 */
    private String authorizationFailure(ScheduleRows.Plan plan,ScheduleDtos.Configuration configuration,
            ScheduleRows.Approval approval,Instant now) {
        try {
            recovery.requireCurrent(plan.recoveryGeneration());
            tasks.requireOwner(plan.ownerId(),configuration.hostIds(),plan.recoveryGeneration());
            var command=commands.snapshot(configuration.commandId(),configuration.parameters(),configuration.timeoutSeconds());
            if (!command.readOnly() || !command.safeRetry()) return "COMMAND_NOT_READ_ONLY_SAFE_RETRY";
            if (command.catalogVersion()!=plan.catalogVersion() || !command.commandHash().equals(plan.commandHash())) return "COMMAND_CATALOG_CHANGED";
            if (approval==null) return "APPROVAL_REQUIRED";
            recovery.requireCurrent(approval.generation());
            if (now.isBefore(approval.windowStart()) || !now.isBefore(approval.windowEnd()) || !now.isBefore(approval.expiresAt()))
                return "APPROVAL_OUTSIDE_WINDOW";
            tasks.requireApprover(approval.approvedBy(),configuration.hostIds(),approval.generation());
            return null;
        } catch (ApiException denied) {
            if (denied.code().equals("TASK_RECOVERY_ISOLATED")) throw denied;
            return denied.code();
        }
    }
    /** 每主机独立判断占位，其他主机不会被一个未知执行阻塞。 */
    private boolean createRuns(Trigger trigger) {
        boolean created=false;
        for (var hostId:trigger.configuration().hostIds()) {
            var decision=trigger.decision();
            if (decision.outcome()==ScheduleDtos.RunOutcome.CREATED && occupied(trigger.plan().id(),hostId))
                decision=new Decision(ScheduleDtos.RunOutcome.SKIPPED_OVERLAP,"ACTIVE_EXECUTION_NOT_RELEASED",trigger.due().count());
            var run=new ScheduleRows.Run(plans.nextIdentity(),trigger.plan().id(),trigger.plan().version(),hostId,
                    trigger.due().latestDue(),trigger.now(),decision.outcome().name(),decision.reason(),null,
                    decision.skippedCount(),trigger.plan().planHash(),trigger.plan().recoveryGeneration());
            if (!plans.run(run)) continue;
            if (decision.outcome()==ScheduleDtos.RunOutcome.CREATED) { createTask(trigger,run); created=true; }
            audit.event(trigger.plan().ownerId().toString(),"schedule:"+decision.outcome().name().toLowerCase(java.util.Locale.ROOT),
                    trigger.plan().id()+"/"+run.id(),decision.outcome()==ScheduleDtos.RunOutcome.BLOCKED?"DENIED":"SUCCESS");
        }
        return created;
    }
    /** 终态且仍未知的任务继续占位，人工复核文字本身不构成进程终止证明。 */
    private boolean occupied(io.lisops.contracts.EntityId planId,io.lisops.contracts.EntityId hostId) {
        var active=plans.active(planId,hostId);
        if (active==null) return false;
        if (!tasks.executionReleased(active.taskId())) return true;
        plans.release(active); return false;
    }
    /** 任务服务加入现有事务，任何一步失败均回滚触发、占位和消息意图。 */
    private void createTask(Trigger trigger,ScheduleRows.Run run) {
        var configuration=trigger.configuration();
        var command=commands.snapshot(configuration.commandId(),configuration.parameters(),configuration.timeoutSeconds());
        var intent=new ScheduledTaskIntent(trigger.plan().ownerId(),run.hostId(),command.commandId(),command.parameters(),
                command.timeoutSeconds(),command.commandHash(),trigger.plan().recoveryGeneration(),trigger.plan().id(),
                trigger.plan().version(),run.scheduledAtUtc(),run.id());
        var task=tasks.createScheduled(intent); plans.attachTask(run.id(),task.id(),trigger.approval().id());
        plans.reserve(new ScheduleRows.Active(trigger.plan().id(),run.hostId(),run.id(),task.id()));
    }
    /** 单次触发事务的固定上下文，避免五个以上位置参数造成串位。 */
    private record Trigger(ScheduleRows.Plan plan,ScheduleDtos.Configuration configuration,
            ZonedOccurrenceResolver.DueSummary due,Decision decision,Instant now,ScheduleRows.Approval approval) {}
    /** 独立触发结果，不能增加或替代任务主状态。 */
    private record Decision(ScheduleDtos.RunOutcome outcome,String reason,long skippedCount) {}
}
