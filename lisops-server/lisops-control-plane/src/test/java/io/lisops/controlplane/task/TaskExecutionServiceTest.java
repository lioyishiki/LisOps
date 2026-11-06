package io.lisops.controlplane.task;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.lisops.contracts.EntityId;
import io.lisops.contracts.task.TaskStatus;
import io.lisops.contracts.task.TaskTransportTypes;
import io.lisops.controlplane.agents.service.TaskAgentAccess;
import io.lisops.controlplane.audit.service.AuditWriter;
import io.lisops.controlplane.task.dto.TaskExecutionPayloads;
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
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 验证未知执行、迟到结果、输出缺失和离线时的持久决策，禁止用消息确认代替执行事实。 */
class TaskExecutionServiceTest {
    private final TaskRepository tasks=mock(TaskRepository.class);
    private final TaskAgentAccess agents=mock(TaskAgentAccess.class);
    private final TaskRecoveryGuard recovery=mock(TaskRecoveryGuard.class);
    private final TaskIntentService intents=mock(TaskIntentService.class);
    private final AuditWriter audit=mock(AuditWriter.class);
    private final EntityId id=new EntityId(100), host=new EntityId(200), agent=new EntityId(300),owner=new EntityId(400);
    private final Instant now=Instant.parse("2026-11-04T01:00:00Z");
    private final String commandHash=SecuritySecrets.sha256("id\n1\n");
    private TaskExecutionServiceImpl execution;
    private StrictRequestJson json;
    private TaskRow row;
    /** 使用真实Jackson严格解码，只替换数据库与外部身份依赖。 */
    @BeforeEach void setUp() throws Exception {
        var mapper=new ObjectMapper().findAndRegisterModules().registerModule(new EntityIdJsonModule());
        var validator=Validation.buildDefaultValidatorFactory().getValidator();
        json=new StrictRequestJson(mapper,validator);
        execution=new TaskExecutionServiceImpl(tasks,recovery,agents,intents,new TaskCommandPolicy(),json,Clock.fixed(now,ZoneOffset.UTC),mock(TaskSourceAuthorization.class),audit);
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
    /** 已认证同次执行的终态冲突必须留独立拒绝审计，不能写入任意载荷正文或覆盖原结果。 */
    @Test void conflictingFinalResultRecordsBoundedAuditWithoutChangingOriginalResult() {
        row=row(TaskStatus.SUCCEEDED,false,SecuritySecrets.sha256(""));
        String persistedHash=resultHash(result("SUCCEEDED",false));when(tasks.resultHash(id,1)).thenReturn(persistedHash);
        var conflicting=result("FAILED",false);conflicting.put("exitCode",1);
        conflicting.put("reason","token=synthetic-sensitive-reason");
        assertThatThrownBy(()->execution.report(report(conflicting))).isInstanceOfSatisfying(ApiException.class,failure->{
            assertThat(failure.code()).isEqualTo("TASK_VERSION_CONFLICT");assertThat(failure.status()).isEqualTo(HttpStatus.CONFLICT);
        });
        verify(audit).denied("agent:"+agent,"task:result:conflict","task:"+id+"/attempt:1","DENIED");
        verifyNoMoreInteractions(audit);
        verify(tasks,never()).saveResult(any(),anyInt(),anyString(),anyString());
        verify(tasks,never()).change(any(),any());verify(tasks,never()).event(any(),anyString(),anyString(),any());
        verify(tasks,never()).releaseSlot(any());
    }
    /** 相同最终结果重放只返回原摘要确认，不能把网络重试记为冲突或重复修改聚合。 */
    @Test void identicalFinalResultIsAcknowledgedWithoutNewAuditOrMutation() {
        row=row(TaskStatus.SUCCEEDED,false,SecuritySecrets.sha256(""));
        var payload=result("SUCCEEDED",false);String persistedHash=resultHash(payload);when(tasks.resultHash(id,1)).thenReturn(persistedHash);
        for(int replay=0;replay<3;replay++) {
            var response=execution.report(report(payload));
            assertThat(response.accepted()).isTrue();assertThat(response.resultAck()).isNotNull();
            assertThat(response.resultAck().outputHash()).isEqualTo(row.outputHash());
        }
        verifyNoInteractions(audit);verify(tasks,never()).change(any(),any());
        verify(tasks,never()).saveResult(any(),anyInt(),anyString(),anyString());verify(tasks,never()).releaseSlot(any());
    }
    /** 身份失效必须在读取任务前拒绝，不能误记为已认证同次执行的结果冲突。 */
    @Test void invalidCurrentConnectionCannotBeRecordedAsAResultConflict() {
        when(agents.currentReport(any())).thenReturn(false);
        assertThatThrownBy(()->execution.report(report(result("FAILED",false)))).isInstanceOfSatisfying(ApiException.class,
                failure->assertThat(failure.code()).isEqualTo("TASK_AGENT_INVALID"));
        verify(tasks,never()).lock(any());verifyNoInteractions(audit);
    }
    /** 旧attempt、不同命令摘要和落后连接代次属于执行绑定冲突，不得冒充最终结果冲突。 */
    @ParameterizedTest @ValueSource(strings={"attempt","commandHash","connectionEpoch"})
    void wrongExecutionBindingCannotBeRecordedAsResultConflict(String mismatch) {
        row=row(TaskStatus.SUCCEEDED,false,SecuritySecrets.sha256(""),"connectionEpoch".equals(mismatch)?2:1);
        var payload=result("FAILED",false);
        if("attempt".equals(mismatch))payload.put("attempt",2);
        if("commandHash".equals(mismatch))payload.put("commandHash","f".repeat(64));
        assertThatThrownBy(()->execution.report(report(payload))).isInstanceOfSatisfying(ApiException.class,
                failure->assertThat(failure.code()).isEqualTo("TASK_VERSION_CONFLICT"));
        verify(tasks,never()).resultHash(any(),anyInt());verifyNoInteractions(audit);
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
        return row(status,requiresReview,outputHash,1);
    }
    /** 允许明确构造落后连接代次，不通过非法零epoch伪造边界。 */
    private TaskRow row(TaskStatus status,boolean requiresReview,String outputHash,long connectionEpoch) {
        return new TaskRow(id,host,owner,"id","{\"args\":[]}",status,1,4,30,commandHash,"generation",now.plusSeconds(30),
                requiresReview,"UNKNOWN",false,false,now,now,null,null,null,null,agent,connectionEpoch,outputHash,0,true,false,null,null);
    }
    /** 与生产严格解码使用相同的具体载荷类型，避免手工拼接摘要掩盖重放差异。 */
    private String resultHash(Map<String,Object> payload) {
        var decoded=json.read(tasks.encode(payload).getBytes(StandardCharsets.UTF_8),TaskExecutionPayloads.Result.class);
        return SecuritySecrets.sha256(tasks.encode(decoded));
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
