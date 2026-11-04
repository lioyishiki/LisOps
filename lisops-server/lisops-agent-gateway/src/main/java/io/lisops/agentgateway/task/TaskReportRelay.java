package io.lisops.agentgateway.task;

import com.fasterxml.jackson.databind.JsonNode;
import io.lisops.agentgateway.auth.AgentControlClient;
import io.lisops.agentgateway.connection.AgentSession;
import io.lisops.agentgateway.connection.GatewayMetrics;
import io.lisops.agentgateway.connection.RouteLeaseRepository;
import io.lisops.agentgateway.protocol.AgentEnvelope;
import io.lisops.agentgateway.protocol.ProtocolFailure;
import io.lisops.foundation.http.ApiException;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.springframework.stereotype.Component;

/** 将任务事实按接收顺序送入控制面；队列满或调用失败均不产生最终确认。 */
@Component
public final class TaskReportRelay {
    private final TaskControlClient tasks;
    private final AgentControlClient identity;
    private final RouteLeaseRepository routes;
    private final GatewayMetrics metrics;
    // 单工人保持 STARTED、输出和结果的接收顺序；有界队列由 Agent 受保护账本承担重放。
    private final ThreadPoolExecutor reports = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(256), Thread.ofPlatform().name("task-report-", 0).factory(), new ThreadPoolExecutor.AbortPolicy());

    /** 注入可信报告客户端和当前连接校验组件。 @param tasks 任务客户端 @param identity 身份复核 @param routes 共享连接租约 @param metrics 固定拒绝原因指标 */
    public TaskReportRelay(TaskControlClient tasks, AgentControlClient identity, RouteLeaseRepository routes, GatewayMetrics metrics) {
        this.tasks = tasks; this.identity = identity; this.routes = routes; this.metrics = metrics;
    }

    /** 非阻塞安排上报，背压不丢失探针持久账本。 @param connection 原始连接 @param envelope 严格校验后的上报 */
    public void submit(AgentSession connection, AgentEnvelope envelope) {
        try { reports.execute(() -> relay(connection, envelope)); }
        catch (RejectedExecutionException full) { metrics.rejected("TASK_REPORT_BACKPRESSURE"); }
    }

    /** 只有控制面持久确认且原连接仍可信时，才让探针回收最终输出。 @param connection 原始连接 @param envelope 上报事实 */
    private void relay(AgentSession connection, AgentEnvelope envelope) {
        try {
            if (!connection.active() || !routes.isCurrent(connection.route())) return;
            JsonNode receipt = tasks.report(connection.route(), connection.credential(), envelope);
            if (!"TASK_RESULT".equals(envelope.type()) || !receipt.path("accepted").isBoolean()
                    || !receipt.path("accepted").booleanValue()
                    || !receipt.path("resultAck").isObject()) return;
            JsonNode ack = receipt.path("resultAck");
            io.lisops.agentgateway.protocol.MetricPayloadGuard.fields(ack,
                    java.util.Set.of("taskId", "attempt", "commandHash", "outputHash"));
            for (String field : java.util.List.of("taskId", "attempt", "commandHash", "outputHash"))
                if (!ack.path(field).equals(envelope.payload().path(field))) throw new ProtocolFailure("INVALID_TASK_RECEIPT");
            if (connection.active() && routes.isCurrent(connection.route()) && identity.valid(connection.route(), connection.credential()))
                connection.send("TASK_RESULT_ACK", envelope.messageId(), ack);
        } catch (ApiException | IOException | ProtocolFailure failed) { metrics.rejected("TASK_REPORT_UNAVAILABLE"); }
    }

    /** 停止后台转发；没有最终确认的事实仍保存在探针账本。 */
    @PreDestroy public void close() { reports.shutdownNow(); }
}
