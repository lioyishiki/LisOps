package io.lisops.controlplane.task.integration;

import io.lisops.controlplane.task.repository.TaskRepository;
import io.lisops.controlplane.task.service.TaskExecutionService;
import io.lisops.foundation.http.ApiException;
import java.time.Clock;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** 有界扫描审批、排队与执行期限，终态竞争由任务事务中的版本CAS裁决。 */
@Component
public class DeadlineFinalizer {
    private static final org.slf4j.Logger LOG=org.slf4j.LoggerFactory.getLogger(DeadlineFinalizer.class);
    private final TaskRepository tasks;
    private final TaskExecutionService execution;
    private final Clock clock;
    /** 注入独立事务服务，避免本类自调用绕过事务代理。 */
    public DeadlineFinalizer(TaskRepository tasks,TaskExecutionService execution,Clock clock) {this.tasks=tasks;this.execution=execution;this.clock=clock;}
    /** 每轮最多一百项；恢复闸门关闭时保留原意图。 */
    @Scheduled(fixedDelay=1000) public void finalizeExpired() {
        try {for(var id:tasks.expired(clock.instant()))execution.expire(id);}
        catch(ApiException isolated) {LOG.warn("task deadline paused code={}",isolated.code());}
    }
}
