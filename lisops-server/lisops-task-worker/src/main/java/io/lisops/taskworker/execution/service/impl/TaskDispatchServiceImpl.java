package io.lisops.taskworker.execution.service.impl;

import com.fasterxml.jackson.databind.JsonNode;
import feign.FeignException;
import io.lisops.foundation.http.ApiException;
import io.lisops.foundation.remote.TaskRemoteApis;
import io.lisops.taskworker.execution.dto.InboxLease;
import io.lisops.taskworker.execution.mapper.TaskInboxMapper.Decision;
import io.lisops.taskworker.execution.repository.TaskInboxRepository;
import io.lisops.taskworker.execution.service.TaskDispatchService;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/** 以数据库租约协调多工人，重复派发保持同一任务尝试，失败有限退避并保留待处置记录。 */
@Service
public final class TaskDispatchServiceImpl implements TaskDispatchService {
    private final TaskInboxRepository inbox;
    private final TaskRemoteApis.Control control;
    private final TaskRemoteApis.Gateway gateway;
    private final MeterRegistry metrics;
    private final String owner = UUID.randomUUID().toString();

    /** 注入持久收件箱和官方远程客户端。 @param inbox 收件箱事务边界 @param control 权威任务控制面 @param gateway 网关首跳客户端 @param metrics 指标出口 */
    public TaskDispatchServiceImpl(TaskInboxRepository inbox, TaskRemoteApis.Control control, TaskRemoteApis.Gateway gateway, MeterRegistry metrics) {
        this.inbox = inbox; this.control = control; this.gateway = gateway; this.metrics = metrics;
    }

    /** 每秒处理有界批次；DB 不可用直接失败，不能伪造已消费或已执行。 */
    @Override @Scheduled(fixedDelayString = "${lisops.tasks.worker-poll-ms:1000}")
    public void dispatchDue() { for (InboxLease lease : inbox.claim(owner)) dispatch(lease); }

    /** 每次网络动作都重新获取权威状态和当前恢复代际。 @param lease 当前持久租约 */
    private void dispatch(InboxLease lease) {
        Decision decision;
        try {
            JsonNode claim = control.claim(Map.of("eventId", Long.toString(lease.eventId()), "taskId", Long.toString(lease.taskId()),
                    "recoveryGeneration", lease.recoveryGeneration()));
            decision = apply(claim);
        } catch (FeignException | ApiException failed) {
            int failures = lease.failureCount() + 1;
            decision = new Decision(failures >= 12 ? "REVIEW" : "PENDING", failures, "TASK_TRANSFER_UNAVAILABLE",
                    Math.min(60, 1 << Math.min(failures, 6)));
        }
        inbox.finish(lease, owner, decision);
        metrics.counter("lisops.task.worker.decisions", "reason", decision.reason()).increment();
    }

    /** 派发成功后继续等待实际进程确认，RUNNING 仍轮询以响应取消。 @param claim 权威领取响应 @return 下一次持久处理决定 */
    private Decision apply(JsonNode claim) {
        if (!claim.path("accepted").isBoolean()) throw unavailable();
        if (claim.path("accepted").booleanValue()) {
            JsonNode delivery = gateway.dispatch(claim);
            if (!delivery.path("sent").isBoolean() || !delivery.path("sent").booleanValue()) throw unavailable();
            return new Decision("PENDING", 0, "AWAITING_EXECUTION_EVIDENCE", 1);
        }
        String reason = claim.path("reason").asText();
        if (reason.equals("TERMINAL")) return new Decision("DONE", 0, "TERMINAL", 0);
        if (Set.of("UNAPPROVED", "APPROVAL_EXPIRED", "AGENT_CHANGED", "MANUAL_REVIEW").contains(reason))
            return new Decision("REVIEW", 0, reason, 0);
        if (!Set.of("RUNNING", "OFFLINE", "CAPACITY", "AWAITING_APPROVAL").contains(reason)) throw unavailable();
        return new Decision("PENDING", 0, reason, reason.equals("RUNNING") ? 1 : 3);
    }

    /** 远端未给明确决定时要求有限退避，禁止默认成功。 @return 可重试异常 */
    private static ApiException unavailable() { return new ApiException("TASK_RESPONSE_INVALID", "任务远端响应无效", org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE); }
}
