package io.lisops.agentgateway.task;

import static io.lisops.agentgateway.task.TaskTestFixtures.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.lisops.agentgateway.auth.AgentControlClient;
import io.lisops.agentgateway.connection.AgentRoute;
import io.lisops.agentgateway.connection.AgentSession;
import io.lisops.agentgateway.connection.GatewayMetrics;
import io.lisops.agentgateway.connection.RouteLeaseRepository;
import io.lisops.agentgateway.protocol.AgentEnvelope;
import io.lisops.foundation.http.ApiException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;

/** 验证持久结果确认不能被失败回执、身份变化或其他报告替代。 */
class TaskReportRelayTest {
    private final TaskControlClient tasks = mock(TaskControlClient.class);
    private final AgentControlClient identity = mock(AgentControlClient.class);
    private final RouteLeaseRepository routes = mock(RouteLeaseRepository.class);
    private final GatewayMetrics metrics = mock(GatewayMetrics.class);
    private final AgentRoute original = route("gateway-a");
    private final AgentSession connection = mock(AgentSession.class);
    private TaskReportRelay relay;
    private AgentEnvelope report;
    private ObjectNode receipt;

    /**
     * 每例独立持有工人，报告与确认均使用真实协议样例。
     * @throws Exception 任务样例读取失败
     */
    @BeforeEach void prepare() throws Exception {
        report = incoming("task_result"); receipt = receipt(report);
        when(connection.route()).thenReturn(original); when(connection.credential()).thenReturn(CREDENTIAL);
        when(connection.active()).thenReturn(true); when(routes.isCurrent(any())).thenReturn(true);
        when(identity.valid(original, CREDENTIAL)).thenReturn(true);
        when(tasks.report(original, CREDENTIAL, report)).thenReturn(receipt);
        relay = new TaskReportRelay(tasks, identity, routes, metrics);
    }

    /** 回收工人，失败的测试同样不遗留后台线程。 */
    @AfterEach void close() { relay.close(); }

    /**
     * 控制面调用失败时探针必须保留账本，不能收到最终确认。
     * @throws Exception 异步等待或模拟发送失败
     */
    @Test void controlPlaneFailureNeverAcknowledgesResult() throws Exception {
        when(tasks.report(original, CREDENTIAL, report)).thenThrow(
                new ApiException("TASK_TRANSFER_UNAVAILABLE", "任务传输暂不可用", HttpStatus.SERVICE_UNAVAILABLE));
        relay.submit(connection, report); awaitEarlierReports();
        verify(connection, never()).send(anyString(), any(), any());
        verify(metrics).rejected("TASK_REPORT_UNAVAILABLE");
    }

    /**
     * 跨进程 JSON 只接受明确布尔真，字符串或数值不能授权删除账本。
     * @param accepted 控制面回执中的原始 accepted JSON
     * @throws Exception JSON 读取、异步等待或模拟发送失败
     */
    @ParameterizedTest @ValueSource(strings = {"false", "\"true\"", "1", "null", "{}"})
    void nonBooleanOrDeclinedReceiptNeverAcknowledges(String accepted) throws Exception {
        receipt.set("accepted", JSON.readTree(accepted));
        relay.submit(connection, report); awaitEarlierReports();
        verify(connection, never()).send(anyString(), any(), any());
        verify(identity, never()).valid(any(), anyString());
    }

    /**
     * 原执行身份和输出摘要必须逐字段相同，不能确认其他尝试的结果。
     * @param field 被替换的确认身份或摘要字段
     * @throws Exception 异步等待或模拟发送失败
     */
    @ParameterizedTest @ValueSource(strings = {"taskId", "attempt", "commandHash", "outputHash"})
    void finalAckMustMatchEveryOriginalReportField(String field) throws Exception {
        ((ObjectNode) receipt.path("resultAck")).put(field, "different");
        relay.submit(connection, report); awaitEarlierReports();
        verify(connection, never()).send(anyString(), any(), any());
        verify(metrics).rejected("TASK_REPORT_UNAVAILABLE");
    }

    /**
     * 确认对象缺字段、多字段或不是对象时均不能传给探针。
     * @param shape 非法最终确认形状
     * @throws Exception 异步等待或模拟发送失败
     */
    @ParameterizedTest @ValueSource(strings = {"missing", "extra", "not-object"})
    void malformedFinalAckNeverReachesAgent(String shape) throws Exception {
        var ack = (ObjectNode) receipt.path("resultAck");
        switch (shape) {
            case "missing" -> ack.remove("outputHash");
            case "extra" -> ack.put("untrusted", "ignored-by-nobody");
            default -> receipt.putNull("resultAck");
        }
        relay.submit(connection, report); awaitEarlierReports();
        verify(connection, never()).send(anyString(), any(), any());
    }

    /**
     * 只将四字段确认发回原报告消息，控制面其余响应字段不流入 WSS。
     * @throws Exception 异步等待或模拟发送失败
     */
    @Test void matchingPersistedReceiptAcknowledgesOnlyOriginalReport() throws Exception {
        receipt.put("futureMetadata", "must-not-enter-agent-payload");
        relay.submit(connection, report); awaitEarlierReports();
        verify(identity).valid(original, CREDENTIAL);
        verify(connection).send("TASK_RESULT_ACK", report.messageId(), receipt.path("resultAck"));
        verify(connection, times(1)).send(anyString(), any(), any());
    }

    /**
     * STARTED 和输出持久接收不能冒充允许回收整份执行账本的最终确认。
     * @param fixtureName 非最终报告样例名
     * @throws Exception 样例读取、异步等待或模拟发送失败
     */
    @ParameterizedTest @ValueSource(strings = {"task_ack", "task_output"})
    void nonFinalReportsNeverReceiveFinalAcknowledgement(String fixtureName) throws Exception {
        var intermediate = incoming(fixtureName);
        when(tasks.report(original, CREDENTIAL, intermediate)).thenReturn(receipt);
        relay.submit(connection, intermediate); awaitEarlierReports();
        verify(connection, never()).send(anyString(), any(), any());
    }

    /**
     * 控制面处理期间连接关闭、租约被替换或凭据被撤销时，持久成功仍不能确认。
     * @param change 报告往返期间失效的可信条件
     * @throws Exception 异步等待或模拟发送失败
     */
    @ParameterizedTest @ValueSource(strings = {"closed", "route", "identity"})
    void connectionMustRemainTrustedAfterPersistence(String change) throws Exception {
        when(tasks.report(original, CREDENTIAL, report)).thenAnswer(invocation -> {
            switch (change) {
                case "closed" -> when(connection.active()).thenReturn(false);
                case "route" -> when(routes.isCurrent(original)).thenReturn(false);
                default -> when(identity.valid(original, CREDENTIAL)).thenReturn(false);
            }
            return receipt;
        });
        relay.submit(connection, report); awaitEarlierReports();
        verify(connection, never()).send(anyString(), any(), any());
    }

    /**
     * 入队后已失效的连接无需再向控制面发送事实。
     * @throws Exception 异步等待或模拟发送失败
     */
    @Test void staleQueuedReportIsNotTransferred() throws Exception {
        when(routes.isCurrent(original)).thenReturn(false);
        relay.submit(connection, report); awaitEarlierReports();
        verify(tasks, never()).report(original, CREDENTIAL, report);
        verify(connection, never()).send(anyString(), any(), any());
    }

    /**
     * 利用单工人的顺序合同等待先前提交完成，避免负向断言依赖睡眠时间。
     * @throws Exception 工人没有及时到达队列屏障
     */
    private void awaitEarlierReports() throws Exception {
        var reached = new CountDownLatch(1);
        var markerRoute = route("queue-marker"); var marker = mock(AgentSession.class);
        when(marker.route()).thenReturn(markerRoute); when(marker.credential()).thenReturn(CREDENTIAL);
        when(marker.active()).thenReturn(true);
        var envelope = incoming("task_ack");
        when(tasks.report(markerRoute, CREDENTIAL, envelope)).thenAnswer(invocation -> {
            reached.countDown(); return JSON.createObjectNode().put("accepted", true);
        });
        relay.submit(marker, envelope);
        assertTrue(reached.await(2, TimeUnit.SECONDS), "任务中继没有完成先前提交的报告");
    }
}
