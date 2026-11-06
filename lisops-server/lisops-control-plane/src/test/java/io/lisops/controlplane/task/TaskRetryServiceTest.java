package io.lisops.controlplane.task;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.lisops.contracts.EntityId;
import io.lisops.contracts.task.TaskStatus;
import io.lisops.controlplane.audit.service.AuditWriter;
import io.lisops.controlplane.identity.dto.IdentityDtos;
import io.lisops.controlplane.identity.service.SecurityAccess;
import io.lisops.controlplane.task.dto.TaskDtos;
import io.lisops.controlplane.task.dto.TaskRow;
import io.lisops.controlplane.task.integration.TaskRecoveryGuard;
import io.lisops.controlplane.task.mapper.TaskMapper;
import io.lisops.controlplane.task.repository.TaskRepository;
import io.lisops.controlplane.task.service.TaskIntentService;
import io.lisops.controlplane.task.service.impl.TaskRetryServiceImpl;
import io.lisops.controlplane.task.validation.TaskCommandPolicy;
import io.lisops.foundation.http.ApiException;
import io.lisops.foundation.persistence.id.SnowflakeIds;
import io.lisops.foundation.security.SecuritySecrets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 验证显式重试的新审批边界、不可变终态与未知进程禁重跑约束。 */
class TaskRetryServiceTest {
    private final TaskMapper mapper=mock(TaskMapper.class);
    private final SecurityAccess access=mock(SecurityAccess.class);
    private final TaskRecoveryGuard recovery=mock(TaskRecoveryGuard.class);
    private final TaskIntentService intents=mock(TaskIntentService.class);
    private final AuditWriter audit=mock(AuditWriter.class);
    private final TaskCommandPolicy commands=spy(new TaskCommandPolicy());
    private final EntityId id=new EntityId(100), host=new EntityId(200), owner=new EntityId(300);
    private final Instant now=Instant.parse("2026-11-04T01:00:00Z");
    private final TaskDtos.Retry request=new TaskDtos.Retry(4,"retry-request-001","再次确认主机身份");
    private TaskRetryServiceImpl retries;
    private TaskRow original;
    private TaskRow inserted;

    /** 使用真实仓储转换与目录规则，只替换外部权威和 SQL 执行。 */
    @BeforeEach void setUp() {
        var ids=mock(SnowflakeIds.class);when(ids.generate()).thenReturn(1000L,1001L);
        var clock=Clock.fixed(now,ZoneOffset.UTC);
        var tasks=new TaskRepository(mapper,new ObjectMapper(),ids,clock);
        retries=new TaskRetryServiceImpl(tasks,access,recovery,commands,intents,audit,clock);
        original=row(TaskStatus.FAILED,false,true,1);
        when(access.current()).thenReturn(new IdentityDtos.Principal(owner,"operator",Set.of("task:create"),"generation"));
        when(mapper.lock(id)).thenAnswer(call->original);
        when(mapper.insert(any(),anyString())).thenAnswer(call->{inserted=call.getArgument(0);return 1;});
        when(mapper.find(any())).thenAnswer(call->inserted);
    }

    /** 可信失败的安全目录只生成新意图，审批和执行消息必须留待下一次独立审批。 */
    @Test void trustedTerminationCreatesIndependentPendingIntent() {
        var pending=retries.retry(id,request);
        assertThat(pending.status()).isEqualTo(TaskStatus.CREATED);
        assertThat(pending.id()).isNotEqualTo(id);
        assertThat(pending.attempt()).isEqualTo(2);
        assertThat(pending.retryOfTaskId()).isEqualTo(id);
        assertThat(pending.retryOfAttempt()).isEqualTo(1);
        assertThat(pending.ownerId()).isEqualTo(owner);
        assertThat(pending.parameters()).containsKey("args");
        assertThat(pending.deadline()).isEqualTo(now.plusSeconds(900));
        verify(mapper,never()).change(any(),any());
        verify(mapper,never()).approval(any());verify(mapper,never()).outbox(any());
        verify(intents).requireOwner(owner,Set.of(host),"generation");
    }

    /** 并发或客户端重复申请必须返回同一个新意图。 */
    @Test void sameSourceAndIdempotencyKeyReturnsSameIntent() {
        var first=retries.retry(id,request);
        when(mapper.idempotent(owner,request.idempotencyKey())).thenReturn(inserted);
        assertThat(retries.retry(id,request)).isEqualTo(first);
        verify(mapper,times(1)).insert(any(),anyString());verify(mapper,times(1)).event(any());
    }

    /** 同键独立创建或别的来源不能冒充本次重试。 */
    @Test void reusedKeyWithDifferentIntentIsRejected() {
        when(mapper.idempotent(owner,request.idempotencyKey())).thenReturn(original);
        assertRejected();verify(mapper,never()).insert(any(),anyString());
    }

    /** 未知终态即使人工将占位标为释放，也不能通过安全重试入口重跑。 */
    @Test void unknownExecutionCannotRetry() {
        original=row(TaskStatus.FAILED,true,true,1);assertRejected();
        verify(mapper,never()).insert(any(),anyString());
    }

    /** 没有可信终止证明时终态不能解除并发占位。 */
    @Test void unreleasedExecutionCannotRetry() {
        original=row(TaskStatus.TIMED_OUT,false,false,1);assertRejected();
    }

    /** 正在运行的任务不能通过新申请形成并行执行。 */
    @Test void activeExecutionCannotRetry() {
        original=row(TaskStatus.RUNNING,false,true,1);assertRejected();
    }

    /** 当前目录撤销只读或安全重试声明后，历史许可不再有效。 */
    @Test void revokedCatalogSafetyCannotRetry() {
        var safe=commands.snapshot("id",java.util.Map.of("args",java.util.List.of()),30);
        doReturn(new TaskCommandPolicy.Snapshot(safe.commandId(),safe.parameters(),safe.timeoutSeconds(),safe.catalogVersion(),
                safe.commandHash(),false,true)).when(commands).snapshot(anyString(),anyMap(),anyInt());
        assertRejected();
    }

    /** 序号上限与过期版本均拒绝创建新意图。 */
    @Test void attemptLimitAndStaleVersionAreRejected() {
        original=row(TaskStatus.FAILED,false,true,100);assertRejected();
        original=row(TaskStatus.FAILED,false,true,1);
        assertThatThrownBy(()->retries.retry(id,new TaskDtos.Retry(3,"retry-request-002","旧版本"))).isInstanceOf(ApiException.class);
    }

    /** 主机权限被撤销后不能依靠原任务的旧创建权限重试。 */
    @Test void revokedHostGrantCannotRetry() {
        doThrow(new ApiException("HOST_FORBIDDEN","主机未授权",HttpStatus.FORBIDDEN)).when(access).requireHost(host);
        assertRejected();verify(mapper,never()).insert(any(),anyString());
    }

    /** 原恢复代际不匹配时，旧执行不得以新任务身份绕过隔离。 */
    @Test void staleGenerationCannotRetry() {
        doThrow(TaskRepository.conflict()).when(recovery).requireCurrent("generation");assertRejected();
        verify(mapper,never()).insert(any(),anyString());
    }

    /** 统一断言业务拒绝，避免把参数或数据库错误当作预期结果。 */
    private void assertRejected() {assertThatThrownBy(()->retries.retry(id,request)).isInstanceOf(ApiException.class);}

    /** 构造当前目录下的原任务，覆盖终态、未知、占位与序号边界。 */
    private TaskRow row(TaskStatus status,boolean unknown,boolean released,int attempt) {
        return new TaskRow(id,host,new EntityId(400),"id","{\"args\":[]}",status,attempt,4,30,
                SecuritySecrets.sha256("id\n1\n"),"generation",now.minusSeconds(1),unknown,null,false,released,now,now,
                null,null,null,null,null,null,null,0,true,false,null,null);
    }
}
