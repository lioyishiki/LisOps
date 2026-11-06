package io.lisops.controlplane.task.service.impl;

import io.lisops.contracts.EntityId;
import io.lisops.contracts.task.TaskStatus;
import io.lisops.controlplane.identity.service.SecurityAccess;
import io.lisops.controlplane.task.dto.TaskDtos;
import io.lisops.controlplane.task.integration.TaskRecoveryGuard;
import io.lisops.controlplane.task.repository.TaskOutboxRepository;
import io.lisops.controlplane.task.repository.TaskRepository;
import io.lisops.controlplane.task.service.TaskDeliveryService;
import java.util.Map;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 受权恢复原消息的发布周期；旧代际和已终结任务不得借恢复入口重跑。 */
@Service
public class TaskDeliveryServiceImpl implements TaskDeliveryService {
    private final TaskRepository tasks;
    private final TaskOutboxRepository outbox;
    private final SecurityAccess access;
    private final TaskRecoveryGuard recovery;
    /** 注入权限与原任务持久意图。 */
    public TaskDeliveryServiceImpl(TaskRepository tasks,TaskOutboxRepository outbox,SecurityAccess access,TaskRecoveryGuard recovery) {
        this.tasks=tasks;this.outbox=outbox;this.access=access;this.recovery=recovery;
    }
    /** 仅恢复控制面未发布且耗尽的原 outbox，已发布消息及 Worker 待处置记录不在此入口复活。 */
    @Override @Transactional public TaskDtos.TaskView resume(EntityId id,TaskDtos.Approval request) {
        access.requireAction("task:approve");var row=tasks.lock(id);access.requireHost(row.hostId());
        recovery.requireCurrent(row.recoveryGeneration());
        if(row.version()!=request.version() || row.status().terminal() || row.status()==TaskStatus.CREATED
                || (row.requiresManualReview()&&!row.cancelRequested())
                || outbox.resume(id,row.recoveryGeneration())==0)throw TaskRepository.conflict();
        tasks.change(row,Map.of("reviewReason","已人工恢复原事件的有限投递周期"));
        tasks.event(id,"DELIVERY_RESUMED",request.reason(),access.current().userId());
        recovery.requireCurrent(row.recoveryGeneration());return tasks.view(tasks.find(id));
    }
}
