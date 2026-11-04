package io.lisops.controlplane.task;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.lisops.contracts.EntityId;
import io.lisops.contracts.task.TaskStatus;
import io.lisops.contracts.task.TaskTransportTypes;
import io.lisops.controlplane.agents.service.TaskAgentAccess;
import io.lisops.controlplane.task.dto.TaskRow;
import io.lisops.controlplane.task.repository.TaskRepository;
import io.lisops.controlplane.task.service.TaskIntentService;
import io.lisops.controlplane.task.service.TaskSourceAuthorization;
import io.lisops.controlplane.task.service.impl.TaskExecutionServiceImpl;
import io.lisops.controlplane.task.validation.TaskCommandPolicy;
import io.lisops.controlplane.task.integration.TaskRecoveryGuard;
import io.lisops.foundation.http.EntityIdJsonModule;
import io.lisops.foundation.http.StrictRequestJson;
import io.lisops.foundation.http.ApiException;
import io.lisops.foundation.security.SecuritySecrets;
import jakarta.validation.Validation;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 验证未知执行、迟到结果、输出缺失和离线时的持久决策，禁止用消息确认代替执行事实。 */
class TaskExecutionServiceTest {
    private final TaskRepository tasks=mock(TaskRepository.class);
    private final TaskAgentAccess agents=mock(TaskAgentAccess.class);
    private final TaskRecoveryGuard recovery=mock(TaskRecoveryGuard.class);
    private final TaskIntentService intents=mock(TaskIntentService.class);
    private final EntityId id=new EntityId(100), host=new EntityId(200), agent=new EntityId(300),owner=new EntityId(400);
    private final Instant now=Instant.parse("2026-11-04T01:00:00Z");
    private final String commandHash=SecuritySecrets.sha256("id\n1\n");
    private TaskExecutionServiceImpl execution;
    private TaskRow row;
    /** 使用真实Jackson严格解码，只替换数据库与外部身份依赖。 */
    @BeforeEach void setUp() throws Exception {
        var mapper=new ObjectMapper().findAndRegisterModules().registerModule(new EntityIdJsonModule());
        var validator=Validation.buildDefaultValidatorFactory().getValidator();
        execution=new TaskExecutionServiceImpl(tasks,recovery,agents,intents,new TaskCommandPolicy(),new StrictRequestJson(mapper,validator),Clock.fixed(now,ZoneOffset.UTC),mock(TaskSourceAuthorization.class));
        row=row(TaskStatus.RUNNING);
        when(tasks.lock(id)).thenAnswer(call->row);
        when(tasks.encode(any())).thenAnswer(call->mapper.writeValueAsString(call.getArgument(0)));
        when(tasks.output(id,1,-1,1024)).thenReturn(List.of());
        when(tasks.parameters(any())).thenReturn(Map.of("args",List.of()));
        when(agents.currentReport(any())).thenReturn(true);
    }
    /** 丢失进程证明的UNKNOWN结果即便已持久接收也不释放并发占位。 */
    @Test void unknownResultRetainsExecutionSlotAndReviewFlag() {
        var response=execution.report(report(result("FAILED",true)));
        assertThat(response.accepted()).isTrue();
        verify(tasks,never()).releaseSlot(any());
        @SuppressWarnings("unchecked") var changes=ArgumentCaptor.forClass(Map.class);
        verify(tasks).change(eq(row),changes.capture());
        assertThat(changes.getValue()).containsEntry("requiresManualReview",true).containsEntry("status",TaskStatus.FAILED)
                .doesNotContainKey("executionReleased");
    }
    /** 先到的UNKNOWN拒绝确认不构成未启动证明，不能抢先释放占位。 */
    @Test void unknownRejectedAckKeepsSlotUntilTrustedTermination() {
        row=row(TaskStatus.DISPATCHED);
        var payload=new HashMap<String,Object>();payload.put("taskId",id.toString());payload.put("attempt",1);
        payload.put("commandHash",commandHash);payload.put("status","REJECTED");payload.put("pid",null);
        payload.put("startedAt",null);payload.put("reason","EXECUTION_RESULT_UNKNOWN");
        var report=new TaskTransportTypes.Report(agent,host,1,"generation","connection","gateway",1,"TASK_ACK",payload);
        execution.report(report);
        @SuppressWarnings("unchecked") var changes=ArgumentCaptor.forClass(Map.class);
        verify(tasks).change(eq(row),changes.capture());
        assertThat(changes.getValue()).containsEntry("requiresManualReview",true).doesNotContainKeys("executionReleased","status");
        verify(tasks,never()).releaseSlot(any());
    }
    /** 超时后的可信结果只保留证据并释放真实已终止进程占位，不回退主状态。 */
    @Test void lateResultCannotReverseTerminalState() {
        row=row(TaskStatus.TIMED_OUT);
        execution.report(report(result("SUCCEEDED",false)));
        @SuppressWarnings("unchecked") var changes=ArgumentCaptor.forClass(Map.class);
        verify(tasks).change(eq(row),changes.capture());
        assertThat(changes.getValue()).doesNotContainKey("status").containsEntry("executionReleased",true)
                .containsEntry("requiresManualReview",false).containsEntry("reviewReason",null);
        verify(tasks).releaseSlot(id);
        verify(tasks).event(eq(id),eq("TERMINATION_CONFIRMED"),anyString(),isNull());
    }
    /** 先到拒绝确认造成的未知可由首次完整可信最终结果解除，历史拒绝事件保留。 */
    @Test void trustedResultResolvesRejectedAckUncertainty() {
        row=row(TaskStatus.DISPATCHED,true,null);
        execution.report(report(result("FAILED",false)));
        @SuppressWarnings("unchecked") var changes=ArgumentCaptor.forClass(Map.class);
        verify(tasks).change(eq(row),changes.capture());
        assertThat(changes.getValue()).containsEntry("status",TaskStatus.FAILED).containsEntry("executionReleased",true)
                .containsEntry("requiresManualReview",false).containsEntry("reviewReason",null);
        verify(tasks).releaseSlot(id);
    }
    /** 已写入最终UNKNOWN账本不能通过另一个互相矛盾的结果伪造可信终止。 */
    @Test void persistedUnknownFinalResultCannotBeOverwritten() {
        row=row(TaskStatus.FAILED,true,SecuritySecrets.sha256(""));
        when(tasks.resultHash(id,1)).thenReturn("f".repeat(64));
        assertThatThrownBy(()->execution.report(report(result("FAILED",false)))).isInstanceOf(ApiException.class);
        verify(tasks,never()).releaseSlot(any());verify(tasks,never()).change(any(),any());
    }
    /** 最终块数未齐全时不确认结果，Agent必须继续保留和重放账本。 */
    @Test void missingOutputCannotAcknowledgeFinalResult() {
        var payload=result("SUCCEEDED",false);payload.put("outputChunks",1);
        assertThat(execution.report(report(payload)).accepted()).isFalse();
        verify(tasks,never()).change(any(),any());verify(tasks,never()).saveResult(any(),anyInt(),anyString(),anyString());
    }
    /** 离线不占用执行容量，Worker可延后原意图。 */
    @Test void offlineClaimDoesNotAcquireSlot() {
        row=row(TaskStatus.QUEUED);
        var event=new EntityId(500);when(tasks.matchingEvent(event,id)).thenReturn(1);when(tasks.approver(row)).thenReturn(new EntityId(600));
        var response=execution.claim(new TaskTransportTypes.ClaimRequest(event,id,"generation"));
        assertThat(response.reason()).isEqualTo("OFFLINE");verify(tasks,never()).acquireSlot(any());
    }
    /** 回执摘要冲突不可以幂等成功掩盖。 */
    @Test void wrongOutputHashCannotFinalize() {
        var payload=result("SUCCEEDED",false);payload.put("outputHash","f".repeat(64));
        assertThat(execution.report(report(payload)).accepted()).isFalse();verify(tasks,never()).releaseSlot(any());
    }
    /** 构造明确真实语义的聚合快照。 */
    private TaskRow row(TaskStatus status) {
        return row(status,status==TaskStatus.TIMED_OUT,null);
    }
    /** 为当前未知与已持久最终摘要分别构造边界快照。 */
    private TaskRow row(TaskStatus status,boolean requiresReview,String outputHash) {
        return new TaskRow(id,host,owner,"id","{\"args\":[]}",status,1,4,30,commandHash,"generation",now.plusSeconds(30),
                requiresReview,"UNKNOWN",false,false,now,now,null,null,null,null,agent,1L,outputHash,0,true,false,null,null);
    }
    /** 构造完整且有界的最终载荷。 */
    private Map<String,Object> result(String status,boolean unknown) {
        var payload=new HashMap<String,Object>();payload.put("taskId",id.toString());payload.put("attempt",1);payload.put("commandHash",commandHash);
        payload.put("status",status);payload.put("exitCode",unknown?null:0);payload.put("startedAt",now.minusSeconds(1).toString());
        payload.put("finishedAt",now.toString());payload.put("requiresManualReview",unknown);payload.put("reason",unknown?"EXECUTION_RESULT_UNKNOWN":"COMPLETED");
        payload.put("truncated",false);payload.put("outputChunks",0);payload.put("outputBytes",0);payload.put("outputHash",SecuritySecrets.sha256(""));return payload;
    }
    /** 绑定原任务的当前可信连接。 */
    private TaskTransportTypes.Report report(Map<String,Object> payload) {
        return new TaskTransportTypes.Report(agent,host,1,"generation","connection","gateway",1,"TASK_RESULT",payload);
    }
}
