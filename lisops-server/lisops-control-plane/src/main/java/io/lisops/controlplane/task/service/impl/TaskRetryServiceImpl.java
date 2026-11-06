package io.lisops.controlplane.task.service.impl;

import io.lisops.contracts.EntityId;
import io.lisops.contracts.task.TaskStatus;
import io.lisops.controlplane.audit.service.AuditWriter;
import io.lisops.controlplane.identity.service.SecurityAccess;
import io.lisops.controlplane.task.dto.TaskDtos;
import io.lisops.controlplane.task.dto.TaskRow;
import io.lisops.controlplane.task.integration.TaskRecoveryGuard;
import io.lisops.controlplane.task.repository.TaskRepository;
import io.lisops.controlplane.task.service.TaskIntentService;
import io.lisops.controlplane.task.service.TaskRetryService;
import io.lisops.controlplane.task.validation.TaskCommandPolicy;
import java.time.Clock;
import java.util.Objects;
import java.util.Set;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 保守重试事务：重新授权、重新审批和独立任务身份共同防止未知执行被重放。 */
@Service
public class TaskRetryServiceImpl implements TaskRetryService {
    private final TaskRepository tasks;
    private final SecurityAccess access;
    private final TaskRecoveryGuard recovery;
    private final TaskCommandPolicy commands;
    private final TaskIntentService intents;
    private final AuditWriter audit;
    private final Clock clock;

    /**
     * 注入已有权威和持久化合同，不创建第二套任务发送链路。
     *
     * @param tasks 原任务与新意图持久化
     * @param access 当前请求授权
     * @param recovery 外部可信恢复代际
     * @param commands 统一命令目录与摘要规则
     * @param intents 创建人及执行能力校验
     * @param audit 现有业务审计
     * @param clock UTC 时钟
     */
    public TaskRetryServiceImpl(TaskRepository tasks, SecurityAccess access, TaskRecoveryGuard recovery,
                                TaskCommandPolicy commands, TaskIntentService intents, AuditWriter audit, Clock clock) {
        this.tasks=tasks; this.access=access; this.recovery=recovery; this.commands=commands;
        this.intents=intents; this.audit=audit; this.clock=clock;
    }

    /** 根据中文合同创建新待审批意图，原任务和旧回执均不作修改。 */
    @Override
    @Transactional
    public TaskDtos.TaskView retry(EntityId id, TaskDtos.Retry request) {
        access.requireAction("task:create");
        TaskRow original=tasks.lock(id);
        access.requireHost(original.hostId());
        recovery.requireCurrent(original.recoveryGeneration());
        requireSafeTermination(original, request.version());
        EntityId owner=access.current().userId();
        intents.requireOwner(owner, Set.of(original.hostId()), original.recoveryGeneration());
        TaskRow existing=tasks.idempotent(owner, request.idempotencyKey());
        if(existing!=null) return identical(existing, original);
        TaskRow pending=newIntent(original, owner);
        if(!tasks.insert(pending, request.idempotencyKey()))
            return identical(tasks.idempotent(owner, request.idempotencyKey()), original);
        tasks.event(pending.id(), "RETRY_CREATED", "来源任务 "+id+"，原执行序号 "+original.attempt()+"："+request.reason(), owner);
        audit.event(owner.toString(), "task:create", pending.id().toString(), "SUCCESS");
        recovery.requireCurrent(original.recoveryGeneration());
        return tasks.view(tasks.find(pending.id()));
    }

    /**
     * 同时核验终止证明与当前目录，人工复核意见不能解除未知执行禁重试。
     *
     * @param original 原任务完整快照
     * @param expectedVersion 调用方读取的原版本
     */
    private void requireSafeTermination(TaskRow original, long expectedVersion) {
        // 边界包括未终态、终止未知、旧版本、序号上限以及已撤销的目录安全声明。
        if(original.version()!=expectedVersion || !original.status().terminal() || !original.executionReleased()
                || original.requiresManualReview() || !original.safeRetry() || original.attempt()>=100)
            throw TaskRepository.conflict();
        var snapshot=commands.snapshot(original.commandId(), tasks.parameters(original), original.timeoutSeconds());
        if(!snapshot.readOnly() || !snapshot.safeRetry() || !snapshot.commandHash().equals(original.commandHash()))
            throw TaskRepository.conflict();
    }

    /**
     * 只从原任务复制执行内容，定时审批与执行许可均不继承。
     *
     * @param original 已确认安全的原快照
     * @param owner 当前新申请人
     * @return 尚未审批或发送的独立任务
     */
    private TaskRow newIntent(TaskRow original, EntityId owner) {
        var now=clock.instant();
        return new TaskRow(tasks.nextId(), original.hostId(), owner, original.commandId(), original.parameters(),
                TaskStatus.CREATED, original.attempt()+1, 0, original.timeoutSeconds(), original.commandHash(),
                original.recoveryGeneration(), now.plusSeconds(900), false, null, false, true, now, now,
                null, null, null, null, null, null, null, 0, true, false, original.id(), original.attempt());
    }

    /**
     * 幂等键不能将另一个创建或重试意图冒充本申请。
     *
     * @param existing 已存在的新意图
     * @param original 本申请的原任务
     * @return 绑定同一来源的原幂等结果
     */
    private TaskDtos.TaskView identical(TaskRow existing, TaskRow original) {
        if(!Objects.equals(existing.retryOfTaskId(), original.id())
                || !Objects.equals(existing.retryOfAttempt(), original.attempt())
                || !existing.hostId().equals(original.hostId()) || !existing.commandHash().equals(original.commandHash())
                || existing.timeoutSeconds()!=original.timeoutSeconds()) throw TaskRepository.conflict();
        recovery.requireCurrent(existing.recoveryGeneration());
        return tasks.view(existing);
    }
}
