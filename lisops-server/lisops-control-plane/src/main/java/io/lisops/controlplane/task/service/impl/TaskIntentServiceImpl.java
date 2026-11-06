package io.lisops.controlplane.task.service.impl;

import io.lisops.contracts.EntityId;
import io.lisops.contracts.task.TaskStatus;
import io.lisops.controlplane.agents.service.TaskAgentAccess;
import io.lisops.controlplane.identity.service.BackgroundAuthorization;
import io.lisops.controlplane.task.dto.ScheduledTaskIntent;
import io.lisops.controlplane.task.dto.TaskDtos;
import io.lisops.controlplane.task.dto.TaskRow;
import io.lisops.controlplane.task.repository.TaskRepository;
import io.lisops.controlplane.task.validation.TaskCommandPolicy;
import io.lisops.controlplane.task.service.TaskIntentService;
import io.lisops.controlplane.task.integration.TaskRecoveryGuard;
import java.time.Clock;
import java.util.Set;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.annotation.Propagation;

/** 将定时来源加入既有任务事务，不复制第二套审批或队列执行实现。 */
@Service
public class TaskIntentServiceImpl implements TaskIntentService {
    private final TaskRepository tasks;
    private final TaskRecoveryGuard recovery;
    private final TaskCommandPolicy commands;
    private final BackgroundAuthorization owners;
    private final TaskAgentAccess agents;
    private final Clock clock;
    /** 注入任务合同与授权权威。 */
    public TaskIntentServiceImpl(TaskRepository tasks,TaskRecoveryGuard recovery,TaskCommandPolicy commands,
                                 BackgroundAuthorization owners,TaskAgentAccess agents,Clock clock) {
        this.tasks=tasks;this.recovery=recovery;this.commands=commands;this.owners=owners;this.agents=agents;this.clock=clock;
    }
    /** 将已绑定审批快照的定时来源加入调用方事务和统一任务队列。 {@inheritDoc} */
    @Override @Transactional(propagation=Propagation.MANDATORY) public TaskDtos.TaskView createScheduled(ScheduledTaskIntent intent) {
        requireOwner(intent.ownerId(),Set.of(intent.hostId()),intent.recoveryGeneration());
        var command=commands.snapshot(intent.commandId(),intent.parameters(),intent.timeoutSeconds());
        if(!command.readOnly()||!command.safeRetry()||!command.commandHash().equals(intent.approvalHash()))throw TaskRepository.conflict();
        String key="schedule:"+intent.sourceRunId();
        var existing=tasks.idempotent(intent.ownerId(),key);if(existing!=null)return tasks.view(existing);
        var now=clock.instant();
        var row=new TaskRow(tasks.nextId(),intent.hostId(),intent.ownerId(),command.commandId(),tasks.encode(command.parameters()),TaskStatus.CREATED,
                1,0,intent.timeoutSeconds(),command.commandHash(),intent.recoveryGeneration(),now.plusSeconds(900),false,null,false,true,now,now,
                intent.sourcePlanId(),intent.sourcePlanVersion(),intent.sourceRunId(),intent.scheduledAtUtc(),null,null,null,0,true,false,null,null);
        if(!tasks.insert(row,key))return tasks.view(tasks.idempotent(intent.ownerId(),key));
        tasks.change(row,java.util.Map.of("status",TaskStatus.QUEUED));tasks.enqueue(row,"EXECUTE");
        tasks.event(row.id(),"SCHEDULE_CREATED","已核验定时来源的固定审批和当前创建人权限",intent.ownerId());
        recovery.requireCurrent(intent.recoveryGeneration());return tasks.view(tasks.find(row.id()));
    }
    /** 仅任务已终结且执行已确认释放时允许清理巡检占位，结果未知时继续阻止重叠。 {@inheritDoc} */
    @Override @Transactional(readOnly=true) public boolean executionReleased(EntityId taskId) {
        var task=tasks.find(taskId);
        // 未派发任务的释放标记只表示尚未取得执行槽，不能据此认定整次巡检已经结束。
        return task.status().terminal() && task.executionReleased() && !task.requiresManualReview();
    }
    /** 后台重新核验真实创建人、主机授权与 Linux 执行能力。 {@inheritDoc} */
    @Override public void requireOwner(EntityId ownerId,Set<EntityId> hostIds,String generation) {
        recovery.requireCurrent(generation);owners.requireTaskOwner(ownerId,hostIds,generation);
        for(EntityId host:hostIds)agents.requireLinux(host,generation);
    }
    /** 后台重新核验真实审批人和当前主机授权。 {@inheritDoc} */
    @Override public void requireApprover(EntityId approverId,Set<EntityId> hostIds,String generation) {
        recovery.requireCurrent(generation);owners.requireTaskApprover(approverId,hostIds,generation);
    }
}
