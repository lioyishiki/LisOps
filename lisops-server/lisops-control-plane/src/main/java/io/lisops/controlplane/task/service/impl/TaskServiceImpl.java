package io.lisops.controlplane.task.service.impl;

import io.lisops.contracts.EntityId;
import io.lisops.contracts.task.TaskStatus;
import io.lisops.controlplane.audit.service.AuditWriter;
import io.lisops.controlplane.identity.service.SecurityAccess;
import io.lisops.controlplane.task.dto.TaskDtos;
import io.lisops.controlplane.task.dto.TaskRow;
import io.lisops.controlplane.task.repository.TaskRepository;
import io.lisops.controlplane.task.validation.TaskCommandPolicy;
import io.lisops.controlplane.task.service.TaskIntentService;
import io.lisops.controlplane.task.integration.TaskRecoveryGuard;
import io.lisops.controlplane.task.service.TaskService;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.http.HttpStatus;
import io.lisops.foundation.http.ApiException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 用户任务事务用例：独立审批、资源授权、持久消息和安全终态一起提交。 */
@Service
public class TaskServiceImpl implements TaskService {
    private final TaskRepository tasks;
    private final SecurityAccess access;
    private final TaskRecoveryGuard recovery;
    private final TaskCommandPolicy commands;
    private final TaskIntentService intents;
    private final AuditWriter audit;
    private final Clock clock;
    /** 注入现有业务合同，审批、任务和审计保持单事务。 */
    public TaskServiceImpl(TaskRepository tasks,SecurityAccess access,TaskRecoveryGuard recovery,TaskCommandPolicy commands,
                           TaskIntentService intents,AuditWriter audit,Clock clock) {
        this.tasks=tasks;this.access=access;this.recovery=recovery;this.commands=commands;this.intents=intents;this.audit=audit;this.clock=clock;
    }
    /** 以当前创建权限写入待独立审批意图，幂等键不跨来源复用。 {@inheritDoc} */
    @Override @Transactional public TaskDtos.TaskView create(TaskDtos.Create request) {
        access.requireAction("task:create"); access.requireHost(request.hostId());
        var actor=access.current(); String generation=recovery.currentGeneration();
        intents.requireOwner(actor.userId(),Set.of(request.hostId()),generation);
        var snapshot=commands.snapshot(request.commandId(),request.parameters(),request.timeoutSeconds());
        TaskRow existing=tasks.idempotent(actor.userId(),request.idempotencyKey());
        if(existing!=null) return identical(existing,request,snapshot.commandHash());
        var now=clock.instant();
        var row=new TaskRow(tasks.nextId(),request.hostId(),actor.userId(),snapshot.commandId(),tasks.encode(snapshot.parameters()),
                TaskStatus.CREATED,1,0,request.timeoutSeconds(),snapshot.commandHash(),generation,now.plusSeconds(900),false,null,
                false,true,now,now,null,null,null,null,null,null,null,0,snapshot.safeRetry(),false,null,null);
        if(!tasks.insert(row,request.idempotencyKey())) return identical(tasks.idempotent(actor.userId(),request.idempotencyKey()),request,snapshot.commandHash());
        tasks.event(row.id(),"CREATED","等待独立审批",actor.userId()); audit.event(actor.userId().toString(),"task:create",row.id().toString(),"SUCCESS");
        recovery.requireCurrent(generation); return tasks.view(tasks.find(row.id()));
    }
    /** 同键必须保持主机、命令、期限和原代际完全一致。 */
    private TaskDtos.TaskView identical(TaskRow row,TaskDtos.Create request,String hash) {
        recovery.requireCurrent(row.recoveryGeneration());
        if(row.retryOfTaskId()!=null || row.sourcePlanId()!=null || !row.hostId().equals(request.hostId())
                || !row.commandHash().equals(hash) || row.timeoutSeconds()!=request.timeoutSeconds()) throw TaskRepository.conflict();
        return tasks.view(row);
    }
    /** 查询前同时验证动作及任务所属主机，防止按标识越权读取。 {@inheritDoc} */
    @Override @Transactional(readOnly=true) public TaskDtos.TaskView find(EntityId id) { return tasks.view(authorized(id,"task:read")); }
    /** 分页仅返回当前显式授权主机的任务。 {@inheritDoc} */
    @Override @Transactional(readOnly=true) public TaskDtos.Page<TaskDtos.TaskView> page(EntityId hostId,int page,int size) {
        access.requireAction("task:read"); if(hostId!=null)access.requireHost(hostId);
        if(page<1||size<1||size>100)throw TaskRepository.conflict();
        Set<EntityId> visible=access.visibleHostIds();
        if(visible.isEmpty())return new TaskDtos.Page<>(List.of(),0,page,size);
        return tasks.page(visible,hostId,page,size);
    }
    /** 独立审批在任务状态及 outbox 的同一事务消费。 {@inheritDoc} */
    @Override @Transactional public TaskDtos.TaskView approve(EntityId id,TaskDtos.Approval request) {
        var row=locked(id,"task:approve",request.version()); var actor=access.current().userId();
        if(actor.equals(row.ownerId())) throw new ApiException("TASK_SELF_APPROVAL","必须由其他授权用户审批",HttpStatus.FORBIDDEN);
        if(row.status()!=TaskStatus.CREATED||!clock.instant().isBefore(row.deadline()))throw TaskRepository.conflict();
        intents.requireOwner(row.ownerId(),Set.of(row.hostId()),row.recoveryGeneration());
        var snapshot=commands.snapshot(row.commandId(),tasks.parameters(row),row.timeoutSeconds());
        if(!snapshot.commandHash().equals(row.commandHash()))throw TaskRepository.conflict();
        tasks.approve(row,actor); tasks.change(row,Map.of("status",TaskStatus.QUEUED)); tasks.enqueue(row,"EXECUTE");
        tasks.event(id,"APPROVED",request.reason(),actor); audit.event(actor.toString(),"task:approve",id.toString(),"SUCCESS");
        recovery.requireCurrent(row.recoveryGeneration()); return tasks.view(tasks.find(id));
    }
    /** 拒绝尚未执行的待审批意图，不派发任何执行消息。 {@inheritDoc} */
    @Override @Transactional public TaskDtos.TaskView reject(EntityId id,TaskDtos.Approval request) {
        var row=locked(id,"task:approve",request.version()); var actor=access.current().userId();
        if(actor.equals(row.ownerId()))throw new ApiException("TASK_SELF_APPROVAL","必须由其他授权用户审批",HttpStatus.FORBIDDEN);
        if(row.status()!=TaskStatus.CREATED)throw TaskRepository.conflict();
        tasks.change(row,Map.of("status",TaskStatus.CANCELLED));tasks.event(id,"APPROVAL_REJECTED",request.reason(),actor);
        return tasks.view(tasks.find(id));
    }
    /** 排队任务直接取消，已派发任务等待可信进程终止结果。 {@inheritDoc} */
    @Override @Transactional public TaskDtos.TaskView cancel(EntityId id,TaskDtos.Cancel request) {
        var row=locked(id,"task:cancel",request.version()); var actor=access.current().userId();
        if(row.status().terminal())return tasks.view(row);
        if(row.cancelRequested())return tasks.view(row);
        if(row.status()==TaskStatus.CREATED||row.status()==TaskStatus.QUEUED)
            tasks.change(row,Map.of("status",TaskStatus.CANCELLED,"cancelRequested",true));
        else { tasks.change(row,Map.of("cancelRequested",true)); tasks.enqueue(row,"CANCEL"); }
        tasks.event(id,"CANCEL_REQUESTED",request.reason(),actor); audit.event(actor.toString(),"task:cancel",id.toString(),"SUCCESS");
        return tasks.view(tasks.find(id));
    }
    /** 人工结论只追加审计，不抹除未知执行事实。 {@inheritDoc} */
    @Override @Transactional public TaskDtos.TaskView review(EntityId id,TaskDtos.Review request) {
        var row=locked(id,"task:review",request.version());
        if(!row.requiresManualReview())throw TaskRepository.conflict();
        // 人工意见不是可信进程终止证明；保留未知标记和执行占位。
        tasks.change(row,Map.of("reviewReason","人工已记录复核结论，原执行未知事实保留"));
        tasks.event(id,"MANUAL_REVIEW",request.conclusion(),access.current().userId());
        return tasks.view(tasks.find(id));
    }
    /** 按授权范围返回有界的追加式生命周期事件。 {@inheritDoc} */
    @Override @Transactional(readOnly=true) public List<TaskDtos.Event> events(EntityId id) { authorized(id,"task:read");return tasks.events(id); }
    /** 按执行序号及游标读取已脱敏的有界输出。 {@inheritDoc} */
    @Override @Transactional(readOnly=true) public List<TaskDtos.OutputChunk> output(EntityId id,long afterSequence) {
        var row=authorized(id,"task:read");return tasks.output(id,row.attempt(),afterSequence,100);
    }
    /** 使用请求权威检查主机，防止凭猜测taskId越权。 */
    private TaskRow authorized(EntityId id,String action) { access.requireAction(action);var row=tasks.find(id);access.requireHost(row.hostId());return row; }
    /** 将授权、行锁、版本及外部恢复闸门统一放进当前事务。 */
    private TaskRow locked(EntityId id,String action,long version) {
        authorized(id,action);var row=tasks.lock(id);recovery.requireCurrent(row.recoveryGeneration());
        if(row.version()!=version)throw TaskRepository.conflict();return row;
    }
}
