package io.lisops.controlplane.task.repository;

import io.lisops.contracts.EntityId;
import io.lisops.controlplane.messaging.integration.ReliableBroker;
import io.lisops.controlplane.task.dto.TaskPublishLease;
import io.lisops.controlplane.task.mapper.TaskOutboxMapper;
import io.lisops.controlplane.task.integration.TaskRecoveryGuard;
import java.time.Clock;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/** 发布租约、恢复隔离与有界退避；业务消息不确定时保留原event等待重投或人工处置。 */
@Repository
public class TaskOutboxRepository {
    private final TaskOutboxMapper mapper;
    private final TaskRepository tasks;
    private final TaskRecoveryGuard recovery;
    private final Clock clock;
    /** 注入同数据库事务与外部恢复闸门。 */
    public TaskOutboxRepository(TaskOutboxMapper mapper,TaskRepository tasks,TaskRecoveryGuard recovery,Clock clock) {
        this.mapper=mapper;this.tasks=tasks;this.recovery=recovery;this.clock=clock;
    }
    /**
     * 有界领取并持久生成独立网络尝试。
     * @return 无到期意图时为空
     */
    @Transactional public TaskPublishLease claim() {
        String generation=recovery.currentGeneration();mapper.expireAttempts();
        for(var task:tasks.staleExecutions(generation)) {
            var row=tasks.lock(task);
            if(!row.requiresManualReview()) {
                tasks.change(row,java.util.Map.of("requiresManualReview",true,"reviewReason","RECOVERY_GENERATION_MISMATCH"));
                tasks.event(task,"EXECUTION_RECOVERY_ISOLATED","旧恢复代际执行效果未知，保留占位并要求人工核对",null);
            }
        }
        for(var task:mapper.isolate(generation)) {
            var row=tasks.lock(task);
            var changes=new java.util.HashMap<String,Object>();changes.put("reviewReason","RECOVERY_GENERATION_MISMATCH");
            if(!row.executionReleased())changes.put("requiresManualReview",true);
            tasks.change(row,changes);tasks.event(task,"RECOVERY_ISOLATED","旧恢复代际发布意图被隔离，禁止换代续用",null);
        }
        for(var task:mapper.exhausted())tasks.event(task,"DELIVERY_REVIEW_REQUIRED","最后一次发布租约已过期，等待人工处置",null);
        var row=mapper.candidate(generation);if(row==null)return null;
        var lease=new TaskPublishLease(row.eventId(),row.taskId(),tasks.nextId(),row.attemptNo()+1,row.payload(),generation,row.retryCycleStart());
        mapper.lease(lease);mapper.insertAttempt(lease);recovery.requireCurrent(generation);return lease;
    }
    /**
     * 网络发送前两次保存实际关联坐标，租约失效立即拒绝。
     * @param lease 当前租约
     * @param coordinates 实际坐标
     */
    @Transactional public void started(TaskPublishLease lease,ReliableBroker.Coordinates coordinates) {
        recovery.requireCurrent(lease.recoveryGeneration());
        if(mapper.started(lease,coordinates)!=1)throw TaskRepository.conflict();
    }
    /**
     * 联合结果与当前尝试同时匹配才允许成功；迟到回调不影响新租约。
     * @param lease 当前租约
     * @param outcome 官方联合结果
     */
    @Transactional public void completed(TaskPublishLease lease,ReliableBroker.Outcome outcome) {
        recovery.requireCurrent(lease.recoveryGeneration());
        if(mapper.completeAttempt(lease,outcome)!=1)return;
        if(outcome.published()) {if(mapper.published(lease)!=1)throw TaskRepository.conflict();}
        else {
            int cycle=lease.attemptNo()-lease.retryCycleStart();long seconds=Math.min(60,1L<<Math.min(6,cycle-1));
            mapper.postpone(lease,outcome.reason(),clock.instant().plusSeconds(seconds));
            if(cycle>=8)tasks.event(lease.taskId(),"DELIVERY_REVIEW_REQUIRED",outcome.reason(),null);
        }
    }
    /**
     * 修复拓扑后只恢复尚未发布且进入待处置的原事件，不复活已发布消息或 Worker 记录。
     * @param taskId 任务
     * @param generation 当前代际
     * @return 恢复数
     */
    @Transactional public int resume(EntityId taskId,String generation) {recovery.requireCurrent(generation);return mapper.resume(taskId,generation);}
}
