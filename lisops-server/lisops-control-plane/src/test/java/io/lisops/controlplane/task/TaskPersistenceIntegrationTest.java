package io.lisops.controlplane.task;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.lisops.contracts.EntityId;
import io.lisops.contracts.task.TaskStatus;
import io.lisops.controlplane.messaging.integration.ReliableBroker;
import io.lisops.controlplane.support.MybatisPersistenceTestSupport;
import io.lisops.controlplane.task.dto.TaskDtos;
import io.lisops.controlplane.task.dto.TaskRow;
import io.lisops.controlplane.task.mapper.TaskMapper;
import io.lisops.controlplane.task.mapper.TaskOutboxMapper;
import io.lisops.controlplane.task.repository.TaskOutboxRepository;
import io.lisops.controlplane.task.repository.TaskRepository;
import io.lisops.controlplane.task.integration.TaskRecoveryGuard;
import io.lisops.foundation.http.EntityIdJsonModule;
import io.lisops.foundation.persistence.id.SnowflakeIds;
import io.lisops.foundation.security.SecuritySecrets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 在真实隔离PostgreSQL执行正式迁移与生产MyBatis映射，补充任务基础持久化回归。 */
@EnabledIfEnvironmentVariable(named="LISOPS_TEST_DB_URL",matches=".+")
class TaskPersistenceIntegrationTest {
    private final String schema="p06_tasks_"+UUID.randomUUID().toString().replace("-","");
    private final Instant now=Instant.now().truncatedTo(ChronoUnit.MICROS);
    private final String generation="g".repeat(43);
    private JdbcTemplate jdbc;
    private TransactionTemplate transactions;
    private TaskRepository tasks;
    private TaskOutboxRepository outbox;
    private SnowflakeIds ids;
    /** 使用环境注入的临时身份，凭据不写文件、不输出日志。 */
    @BeforeEach void setUp() throws Exception {
        String url=required("LISOPS_TEST_DB_URL"),user=required("LISOPS_TEST_DB_MIGRATION_USERNAME"),password=required("LISOPS_TEST_DB_MIGRATION_PASSWORD");
        Flyway.configure().dataSource(url,user,password).schemas(schema).defaultSchema(schema).load().migrate();
        var source=new DriverManagerDataSource(url+(url.contains("?")?"&":"?")+"currentSchema="+schema,user,password);
        jdbc=MybatisPersistenceTestSupport.jdbc(source);transactions=new TransactionTemplate(new DataSourceTransactionManager(source));
        var mappings=MybatisPersistenceTestSupport.sqlSession(source,TaskMapper.class,TaskOutboxMapper.class);
        ids=new SnowflakeIds(source);var clock=Clock.fixed(now,ZoneOffset.UTC);
        tasks=new TaskRepository(mappings.getMapper(TaskMapper.class),new ObjectMapper().registerModule(new EntityIdJsonModule()).findAndRegisterModules(),ids,clock);
        var recovery=mock(TaskRecoveryGuard.class);when(recovery.currentGeneration()).thenReturn(generation);
        outbox=new TaskOutboxRepository(mappings.getMapper(TaskOutboxMapper.class),tasks,recovery,clock);
    }
    /** 只清理本测试拥有的随机schema，其他服务数据不受影响。 */
    @AfterEach void tearDown() {if(ids!=null)ids.close();if(jdbc!=null)jdbc.execute("DROP SCHEMA "+schema+" CASCADE");}
    /** 任务与outbox异常时一起回滚，正常提交可正确解析全部记录字段。 */
    @Test void taskAndOutboxCommitOrRollbackTogether() {
        var row=row();
        assertThatThrownBy(()->transactions.executeWithoutResult(status->{tasks.insert(row,"rollback-intent");tasks.enqueue(row,"EXECUTE");throw new IllegalStateException("synthetic rollback");})).isInstanceOf(IllegalStateException.class);
        assertThat(count("tasks")).isZero();assertThat(count("task_outbox")).isZero();
        transactions.executeWithoutResult(status->{tasks.insert(row,"committed-intent");tasks.enqueue(row,"EXECUTE");});
        assertThat(tasks.find(row.id()).commandHash()).isEqualTo(row.commandHash());
        assertThat(tasks.view(tasks.find(row.id())).parameters()).containsEntry("args",java.util.List.of());
        assertThat(count("task_outbox")).isEqualTo(1);
    }
    /** 状态版本CAS不能被旧快照覆盖，输出索引和完整结果摘要有真实唯一约束。 */
    @Test void versionOutputAndResultRemainConsistent() {
        var row=row();transactions.executeWithoutResult(status->tasks.insert(row,"state-output"));
        var snapshot=tasks.find(row.id());transactions.executeWithoutResult(status->tasks.change(snapshot,Map.of("status",TaskStatus.QUEUED)));
        assertThatThrownBy(()->transactions.executeWithoutResult(status->tasks.change(snapshot,Map.of("status",TaskStatus.CANCELLED)))).hasMessageContaining("版本");
        var chunk=new TaskDtos.OutputChunk(1,0,"stdout","中文输出\n",false);
        transactions.executeWithoutResult(status->{assertThat(tasks.appendOutput(row.id(),chunk)).isEqualTo(1);assertThat(tasks.appendOutput(row.id(),chunk)).isZero();});
        assertThat(tasks.output(row.id(),1,-1,100)).containsExactly(chunk);
        transactions.executeWithoutResult(status->tasks.saveResult(row.id(),1,"f".repeat(64),"{\"status\":\"FAILED\"}"));
        assertThat(tasks.resultHash(row.id(),1)).isEqualTo("f".repeat(64));
    }
    /** return+ACK保留原事件，新尝试成功后旧attempt不能重写结果。 */
    @Test void returnedAckCannotPublishAndRetryUsesNewAttempt() {
        var row=row();transactions.executeWithoutResult(status->{tasks.insert(row,"publish-intent");tasks.enqueue(row,"EXECUTE");});
        var first=transactions.execute(status->outbox.claim());assertThat(first).isNotNull();
        transactions.executeWithoutResult(status->{outbox.started(first,new ReliableBroker.Coordinates(UUID.randomUUID(),1));outbox.completed(first,new ReliableBroker.Outcome(false,true,true,"UNROUTABLE"));});
        assertThat(jdbc.queryForObject("SELECT published_at IS NULL FROM task_outbox",Boolean.class)).isTrue();
        jdbc.update("UPDATE task_outbox SET next_attempt_at=CURRENT_TIMESTAMP-INTERVAL '1 second'");
        var second=transactions.execute(status->outbox.claim());assertThat(second.attemptId()).isNotEqualTo(first.attemptId());assertThat(second.eventId()).isEqualTo(first.eventId());
        transactions.executeWithoutResult(status->{outbox.started(second,new ReliableBroker.Coordinates(UUID.randomUUID(),1));outbox.completed(second,new ReliableBroker.Outcome(true,false,true,"ACK_ROUTED"));});
        transactions.executeWithoutResult(status->outbox.completed(first,new ReliableBroker.Outcome(true,false,true,"ACK_ROUTED")));
        assertThat(jdbc.queryForObject("SELECT published_at IS NOT NULL FROM task_outbox",Boolean.class)).isTrue();
        assertThat(count("task_publish_attempts")).isEqualTo(2);
    }
    /** 旧代际消息只能隔离，不创建替代event或改写代际。 */
    @Test void oldGenerationIsQuarantinedWithoutRebinding() {
        var row=row();transactions.executeWithoutResult(status->{tasks.insert(row,"old-generation");tasks.enqueue(row,"EXECUTE");});
        jdbc.update("UPDATE task_outbox SET recovery_generation=?","o".repeat(43));
        var isolatedLease=transactions.execute(status->outbox.claim());
        assertThat(isolatedLease).isNull();
        assertThat(jdbc.queryForObject("SELECT last_reason FROM task_outbox",String.class)).isEqualTo("RECOVERY_GENERATION_MISMATCH");
        assertThat(count("task_publish_attempts")).isZero();assertThat(tasks.events(row.id())).hasSize(1);
    }
    /** 新任务的重试来源和递增序号必须落库，不能被数据库默认值静默改回首次执行。 */
    @Test void explicitRetryPersistsIndependentAttemptAndLogicalSource() {
        var original=row();
        transactions.executeWithoutResult(status->tasks.insert(original,"retry-original"));
        var retry=new TaskRow(tasks.nextId(),original.hostId(),original.ownerId(),original.commandId(),original.parameters(),
                TaskStatus.CREATED,2,0,original.timeoutSeconds(),original.commandHash(),generation,now.plusSeconds(900),
                false,null,false,true,now,now,null,null,null,null,null,null,null,0,true,false,original.id(),1);
        transactions.executeWithoutResult(status->tasks.insert(retry,"retry-derived"));
        var persisted=tasks.find(retry.id());
        assertThat(persisted.attempt()).isEqualTo(2);
        assertThat(persisted.retryOfTaskId()).isEqualTo(original.id());
        assertThat(persisted.retryOfAttempt()).isEqualTo(1);
        assertThat(persisted.status()).isEqualTo(TaskStatus.CREATED);
        assertThat(tasks.find(original.id()).status()).isEqualTo(TaskStatus.CREATED);
        assertThat(count("task_approvals")).isZero();assertThat(count("task_outbox")).isZero();
    }
    /** 创建没有实体外键的受控意图夹具，业务授权由另一个定向测试验证。 */
    private TaskRow row() {
        return new TaskRow(tasks.nextId(),tasks.nextId(),tasks.nextId(),"id","{\"args\":[]}",TaskStatus.CREATED,1,0,30,
                SecuritySecrets.sha256("id\n1\n"),generation,now.plusSeconds(900),false,null,false,true,now,now,
                null,null,null,null,null,null,null,0,true,false,null,null);
    }
    /** 只接受测试代码给出的固定表名。 */
    private long count(String table) {return jdbc.queryForObject("SELECT count(*) FROM "+table,Long.class);}
    /** 必需测试身份由调用方明确注入。 */
    private static String required(String name) {String setting=System.getenv(name);if(setting==null||setting.isBlank())throw new IllegalStateException("缺少测试配置 "+name);return setting;}
}
