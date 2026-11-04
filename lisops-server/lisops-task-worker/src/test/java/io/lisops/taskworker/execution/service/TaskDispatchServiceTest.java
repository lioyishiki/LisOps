package io.lisops.taskworker.execution.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.lisops.foundation.remote.TaskRemoteApis;
import io.lisops.taskworker.execution.dto.InboxLease;
import io.lisops.taskworker.execution.mapper.TaskInboxMapper.Decision;
import io.lisops.taskworker.execution.repository.TaskInboxRepository;
import io.lisops.taskworker.execution.service.impl.TaskDispatchServiceImpl;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 验证传输确认、自动失败上限与离线等待不会误写执行终态。 */
class TaskDispatchServiceTest {
    private final TaskInboxRepository inbox = mock(TaskInboxRepository.class);
    private final TaskRemoteApis.Control control = mock(TaskRemoteApis.Control.class);
    private final TaskRemoteApis.Gateway gateway = mock(TaskRemoteApis.Gateway.class);
    private final ObjectMapper json = new ObjectMapper();
    private final TaskDispatchService service = new TaskDispatchServiceImpl(inbox, control, gateway, new SimpleMeterRegistry());

    /** 网关发送只延后等待，不能直接结束收件箱或伪造执行成功。 */
    @Test void successfulSendStillAwaitsExecutionEvidence() throws Exception {
        InboxLease lease = claim(0);
        when(control.claim(any())).thenReturn(json.readTree("{\"accepted\":true}"));
        when(gateway.dispatch(any())).thenReturn(json.readTree("{\"sent\":true}"));
        service.dispatchDue();
        verify(inbox).finish(eq(lease), anyString(), eq(new Decision("PENDING", 0, "AWAITING_EXECUTION_EVIDENCE", 1)));
    }

    /** 错误类型的成功标记按传输失败处理，第十二次必须持久停止自动尝试。 */
    @Test void malformedConfirmationExhaustsTheFiniteBudget() throws Exception {
        InboxLease lease = claim(11);
        when(control.claim(any())).thenReturn(json.readTree("{\"accepted\":true}"));
        when(gateway.dispatch(any())).thenReturn(json.readTree("{\"sent\":\"true\"}"));
        service.dispatchDue();
        verify(inbox).finish(eq(lease), anyString(), eq(new Decision("REVIEW", 12, "TASK_TRANSFER_UNAVAILABLE", 60)));
    }

    /** 主机离线不耗传输预算；权威终态才将收件箱标为完成。 */
    @Test void offlineAndTerminalDecisionsHaveDifferentPersistenceSemantics() throws Exception {
        InboxLease lease = claim(5);
        when(control.claim(any())).thenReturn(json.readTree("{\"accepted\":false,\"reason\":\"OFFLINE\"}"),
                json.readTree("{\"accepted\":false,\"reason\":\"TERMINAL\"}"));
        service.dispatchDue();
        verify(inbox).finish(eq(lease), anyString(), eq(new Decision("PENDING", 0, "OFFLINE", 3)));
        service.dispatchDue();
        verify(inbox).finish(eq(lease), anyString(), eq(new Decision("DONE", 0, "TERMINAL", 0)));
        verifyNoInteractions(gateway);
    }

    /** 提供本轮租约，不改变生产数据库。 @param failures 先前连续失败 @return 当前租约 */
    private InboxLease claim(int failures) {
        var lease = new InboxLease(9007199254740993L, 9007199254740994L, "g".repeat(43), 1, failures);
        when(inbox.claim(anyString())).thenReturn(List.of(lease));
        return lease;
    }
}
