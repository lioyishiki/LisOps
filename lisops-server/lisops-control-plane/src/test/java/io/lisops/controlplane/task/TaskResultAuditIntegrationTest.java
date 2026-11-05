package io.lisops.controlplane.task;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.lisops.contracts.EntityId;
import io.lisops.contracts.task.TaskStatus;
import io.lisops.contracts.task.TaskTransportTypes;
import io.lisops.controlplane.agents.service.TaskAgentAccess;
import io.lisops.controlplane.audit.mapper.AuditMapper;
import io.lisops.controlplane.audit.repository.AuditRepository;
import io.lisops.controlplane.audit.service.AuditWriter;
import io.lisops.controlplane.audit.service.impl.AuditWriterImpl;
import io.lisops.controlplane.support.MybatisPersistenceTestSupport;
import io.lisops.controlplane.task.dto.TaskDtos;
import io.lisops.controlplane.task.dto.TaskRow;
import io.lisops.controlplane.task.integration.TaskRecoveryGuard;
import io.lisops.controlplane.task.mapper.TaskMapper;
import io.lisops.controlplane.task.repository.TaskRepository;
import io.lisops.controlplane.task.service.TaskExecutionService;
import io.lisops.controlplane.task.service.TaskIntentService;
import io.lisops.controlplane.task.service.TaskSourceAuthorization;
import io.lisops.controlplane.task.service.impl.TaskExecutionServiceImpl;
import io.lisops.controlplane.task.validation.TaskCommandPolicy;
import io.lisops.foundation.config.RuntimeProperties;
import io.lisops.foundation.http.ApiException;
import io.lisops.foundation.http.EntityIdJsonModule;
import io.lisops.foundation.http.RequestContext;
import io.lisops.foundation.http.StrictRequestJson;
import io.lisops.foundation.http.TraceFilter;
import io.lisops.foundation.observability.TracePropagation;
import io.lisops.foundation.observability.TracingTestSupport;
import io.lisops.foundation.persistence.id.SnowflakeIds;
import io.lisops.foundation.security.SecuritySecrets;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.validation.Validation;
import jakarta.validation.ValidatorFactory;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.aop.support.AopUtils;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionTemplate;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** 用真实PG、MyBatis与Spring事务代理验证冲突拒绝审计不会随任务事务回滚消失。 */
@EnabledIfEnvironmentVariable(named="LISOPS_TEST_DB_URL",matches=".+")
class TaskResultAuditIntegrationTest {
    private static final String OUTPUT="task result audit fixture\n";
    private static final String REQUEST_ID="task-result-conflict-request";
    private static final String TRACE_ID="1234567890abcdef1234567890abcdef";
    private final String schema="p06_result_audit_"+UUID.randomUUID().toString().replace("-","");
    private final String generation="g".repeat(43);
    private final Instant now=Instant.now().truncatedTo(ChronoUnit.MICROS);
    private final TaskAgentAccess agents=mock(TaskAgentAccess.class);
    private JdbcTemplate jdbc;
    private AnnotationConfigApplicationContext context;
    private ValidatorFactory validators;
    private TransactionTemplate transactions;
    private TaskRepository tasks;
    private TaskExecutionService execution;
    private EntityId taskId,hostId,agentId;
    private String commandHash;

    /** 迁移随机schema并装配真实事务，机器身份权威在本测试内明确受控。 */
    @BeforeEach void setUp() throws Exception {
        String url=required("LISOPS_TEST_DB_URL"),user=required("LISOPS_TEST_DB_MIGRATION_USERNAME"),password=required("LISOPS_TEST_DB_MIGRATION_PASSWORD");
        Flyway.configure().dataSource(url,user,password).schemas(schema).defaultSchema(schema).load().migrate();
        var source=new DriverManagerDataSource(url+(url.contains("?")?"&":"?")+"currentSchema="+schema,user,password);
        jdbc=MybatisPersistenceTestSupport.jdbc(source);
        context=new AnnotationConfigApplicationContext();context.register(TransactionConfiguration.class);
        context.registerBean(JdbcTemplate.class,()->jdbc);
        context.registerBean(SnowflakeIds.class,()->new SnowflakeIds(source),definition->definition.setDestroyMethodName("close"));
        context.registerBean(Clock.class,()->Clock.fixed(now,ZoneOffset.UTC));
        configureMappings(source);configureExecution();context.refresh();
        transactions=new TransactionTemplate(context.getBean(PlatformTransactionManager.class));
        tasks=context.getBean(TaskRepository.class);execution=context.getBean(TaskExecutionService.class);
        seedSucceededTask();
    }

    /** 关闭本测试上下文与校验资源，仅删除本测试拥有的随机schema。 */
    @AfterEach void tearDown() {
        if(context!=null)context.close();if(validators!=null)validators.close();
        if(jdbc!=null)jdbc.execute("DROP SCHEMA "+schema+" CASCADE");
    }

    /** 正式映射和JSON配置参与同一数据源事务，避免内存替身掩盖传播错误。 */
    private void configureMappings(DriverManagerDataSource source) throws Exception {
        var mappings=MybatisPersistenceTestSupport.sqlSession(source,TaskMapper.class,AuditMapper.class);
        context.registerBean(TaskMapper.class,()->mappings.getMapper(TaskMapper.class));
        context.registerBean(AuditMapper.class,()->mappings.getMapper(AuditMapper.class));
        var mapper=new ObjectMapper().findAndRegisterModules().registerModule(new EntityIdJsonModule());
        context.registerBean(ObjectMapper.class,()->mapper);
        validators=Validation.buildDefaultValidatorFactory();
        context.registerBean(StrictRequestJson.class,()->new StrictRequestJson(mapper,validators.getValidator()));
    }

    /** 只替换外部权威；执行服务和独立审计始终通过Spring生产事务代理调用。 */
    private void configureExecution() {
        when(agents.currentReport(any())).thenReturn(true);
        context.registerBean(TaskAgentAccess.class,()->agents);
        context.registerBean(TaskRecoveryGuard.class,()->mock(TaskRecoveryGuard.class));
        context.registerBean(TaskIntentService.class,()->mock(TaskIntentService.class));
        context.registerBean(TaskSourceAuthorization.class,()->mock(TaskSourceAuthorization.class));
        context.register(TaskRepository.class,AuditRepository.class,AuditWriterImpl.class,TaskCommandPolicy.class,TaskExecutionServiceImpl.class);
    }

    /** 同attempt终态冲突被拒绝时，外层未提交事件回滚，但绑定请求的受限审计必须独立提交。 */
    @Test void conflictingFinalResultRetainsIndependentAuditAfterBusinessRollback() throws Exception {
        var before=aggregate();
        var conflicting=result("FAILED",1,"token=synthetic-sensitive-reason");
        var request=new MockHttpServletRequest("POST","/internal/tasks/v1/report");
        request.addHeader("X-Request-Id",REQUEST_ID);
        request.addHeader("traceparent","00-"+TRACE_ID+"-234567890abcdef1-01");
        assertThat(AopUtils.isAopProxy(execution)).isTrue();
        assertThat(AopUtils.isAopProxy(context.getBean(AuditWriter.class))).isTrue();
        var registry=new SimpleMeterRegistry();
        try(var telemetry=TracingTestSupport.sdk()) {
            var filter=new TraceFilter(new RuntimeProperties("control-plane","task-result-audit","test",null,null,null),registry,new TracePropagation(telemetry));
            assertThatThrownBy(()->filter.doFilter(request,new MockHttpServletResponse(),(incoming,outgoing)->
                    transactions.executeWithoutResult(status->{
                        tasks.event(taskId,"ROLLBACK_FIXTURE","此事件必须随业务冲突回滚",null);
                        execution.report(report(conflicting));
                    }))).isInstanceOfSatisfying(ApiException.class,failure->{
                        assertThat(failure.code()).isEqualTo("TASK_VERSION_CONFLICT");assertThat(failure.status()).isEqualTo(HttpStatus.CONFLICT);
                    });
        } finally { registry.close(); }
        assertThat(RequestContext.current()).isNull();
        assertThat(aggregate()).isEqualTo(before);
        var audits=jdbc.queryForList("SELECT actor_id,action,target,outcome,request_id,trace_id,event_hash FROM audit_events");
        assertThat(audits).hasSize(1);
        assertThat(audits.getFirst()).containsAllEntriesOf(Map.of("actor_id","agent:"+agentId,"action","task:result:conflict",
                "target","task:"+taskId+"/attempt:1","outcome","DENIED","request_id",REQUEST_ID,"trace_id",TRACE_ID));
        assertThat(audits.getFirst().get("event_hash").toString()).matches("[0-9a-f]{64}");
        assertThat(audits.toString()).doesNotContain("synthetic-sensitive-reason","token=",OUTPUT);
    }

    /** 已持久结果重放一百次保持原确认与聚合，不把合法网络重放变成审计噪声。 */
    @Test void identicalFinalResultReplayDoesNotAppendAuditOrChangeAggregate() {
        var before=aggregate();
        for(int replay=0;replay<100;replay++) {
            var response=execution.report(report(result("SUCCEEDED",0,"COMPLETED")));
            assertThat(response.accepted()).isTrue();assertThat(response.resultAck()).isNotNull();
            assertThat(response.resultAck().taskId()).isEqualTo(taskId);
            assertThat(response.resultAck().outputHash()).isEqualTo(SecuritySecrets.sha256(OUTPUT));
        }
        assertThat(aggregate()).isEqualTo(before);assertThat(auditCount()).isZero();
    }

    /** 连接身份失效即拒绝，不得借看似冲突的载荷生成已认证结果冲突记录。 */
    @Test void invalidCurrentConnectionDoesNotCreateAuthenticatedConflictAudit() {
        var before=aggregate();when(agents.currentReport(any())).thenReturn(false);
        assertThatThrownBy(()->execution.report(report(result("FAILED",1,"UNTRUSTED_RESULT"))))
                .isInstanceOfSatisfying(ApiException.class,failure->assertThat(failure.code()).isEqualTo("TASK_AGENT_INVALID"));
        assertThat(aggregate()).isEqualTo(before);assertThat(auditCount()).isZero();
    }

    /** 通过正式仓储状态边建立可验证输出，再由正式服务提交唯一成功结果。 */
    private void seedSucceededTask() {
        taskId=tasks.nextId();hostId=tasks.nextId();agentId=tasks.nextId();commandHash=SecuritySecrets.sha256("id\n1\n");
        var created=new TaskRow(taskId,hostId,tasks.nextId(),"id","{\"args\":[]}",TaskStatus.CREATED,1,0,30,commandHash,generation,
                now.plusSeconds(900),false,null,false,true,now,now,null,null,null,null,null,null,null,0,true,false,null,null);
        transactions.executeWithoutResult(status->{
            tasks.insert(created,"result-audit-fixture");tasks.change(tasks.find(taskId),Map.of("status",TaskStatus.QUEUED));
            tasks.change(tasks.find(taskId),Map.of("status",TaskStatus.DISPATCHED,"agentId",agentId,"connectionEpoch",2L,"executionReleased",false));
            tasks.acquireSlot(tasks.find(taskId));tasks.change(tasks.find(taskId),Map.of("status",TaskStatus.RUNNING));
            tasks.appendOutput(taskId,new TaskDtos.OutputChunk(1,0,"stdout",OUTPUT,false));
            tasks.change(tasks.find(taskId),Map.of("outputBytes",OUTPUT.getBytes(StandardCharsets.UTF_8).length));
            tasks.event(taskId,"STARTED","已建立可验证执行夹具",null);
        });
        assertThat(execution.report(report(result("SUCCEEDED",0,"COMPLETED"))).accepted()).isTrue();
        assertThat(tasks.find(taskId).status()).isEqualTo(TaskStatus.SUCCEEDED);assertThat(auditCount()).isZero();
    }

    /** 保留任务完整数据库快照及所有执行子记录，断言冲突没有隐式改变版本或摘要。 */
    private Map<String,List<String>> aggregate() {
        var snapshot=new HashMap<String,List<String>>();
        snapshot.put("tasks",jdbc.queryForList("SELECT to_jsonb(fixture)::text FROM tasks fixture WHERE id=?",String.class,taskId));
        for(String table:List.of("task_results","task_outputs","task_events","task_execution_slots"))
            snapshot.put(table,jdbc.queryForList("SELECT to_jsonb(fixture)::text FROM "+table+" fixture WHERE task_id=? ORDER BY to_jsonb(fixture)::text",String.class,taskId));
        return snapshot;
    }

    /** 使用同一输出和可信身份，只改变测试所指明的最终状态、退出码及原因。 */
    private Map<String,Object> result(String status,int exitCode,String reason) {
        var payload=new HashMap<String,Object>();payload.put("taskId",taskId.toString());payload.put("attempt",1);payload.put("commandHash",commandHash);
        payload.put("status",status);payload.put("exitCode",exitCode);payload.put("startedAt",now.minusSeconds(1).toString());
        payload.put("finishedAt",now.toString());payload.put("requiresManualReview",false);payload.put("reason",reason);payload.put("truncated",false);
        payload.put("outputChunks",1);payload.put("outputBytes",OUTPUT.getBytes(StandardCharsets.UTF_8).length);payload.put("outputHash",SecuritySecrets.sha256(OUTPUT));
        return payload;
    }

    /** 将报告绑定到夹具真实任务的可信连接代次，不弱化执行身份合同。 */
    private TaskTransportTypes.Report report(Map<String,Object> payload) {
        return new TaskTransportTypes.Report(agentId,hostId,2,generation,"connection","gateway",1,"TASK_RESULT",payload);
    }

    /** 读取隔离schema中的追加审计总数，不与其它测试或业务数据混计。 */
    private long auditCount() { return jdbc.queryForObject("SELECT count(*) FROM audit_events",Long.class); }

    /** 要求调用方明确注入测试数据库身份，缺失时不连接默认环境。 */
    private static String required(String name) {
        String setting=System.getenv(name);if(setting==null||setting.isBlank())throw new IllegalStateException("缺少测试配置 "+name);return setting;
    }

    /** 使用标准Spring事务拦截器验证REQUIRED与REQUIRES_NEW的真实提交边界。 */
    @Configuration(proxyBeanMethods=false) @EnableTransactionManagement
    static class TransactionConfiguration {
        /** 为隔离测试数据源提供正式JDBC事务管理器。 */
        @Bean PlatformTransactionManager transactions(JdbcTemplate jdbc) { return new DataSourceTransactionManager(jdbc.getDataSource()); }
    }
}
