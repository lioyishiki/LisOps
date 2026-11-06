package io.lisops.controlplane.schedule;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.lisops.contracts.EntityId;
import io.lisops.contracts.task.TaskStatus;
import io.lisops.controlplane.agents.service.TaskAgentAccess;
import io.lisops.controlplane.audit.mapper.AuditMapper;
import io.lisops.controlplane.audit.repository.AuditRepository;
import io.lisops.controlplane.audit.service.impl.AuditWriterImpl;
import io.lisops.controlplane.identity.service.BackgroundAuthorization;
import io.lisops.controlplane.schedule.dto.ScheduleDtos;
import io.lisops.controlplane.schedule.dto.ScheduleRows;
import io.lisops.controlplane.schedule.mapper.ScheduleMapper;
import io.lisops.controlplane.schedule.repository.ScheduleRepository;
import io.lisops.controlplane.schedule.service.ScheduledPlanDispatcher;
import io.lisops.controlplane.schedule.service.impl.ScheduledPlanDispatcherImpl;
import io.lisops.controlplane.schedule.validation.QuartzSixFieldValidator;
import io.lisops.controlplane.schedule.validation.ZonedOccurrenceResolver;
import io.lisops.controlplane.support.MybatisPersistenceTestSupport;
import io.lisops.controlplane.task.integration.TaskRecoveryGuard;
import io.lisops.controlplane.task.mapper.TaskMapper;
import io.lisops.controlplane.task.repository.TaskRepository;
import io.lisops.controlplane.task.service.TaskIntentService;
import io.lisops.controlplane.task.service.impl.TaskIntentServiceImpl;
import io.lisops.controlplane.task.validation.TaskCommandPolicy;
import io.lisops.foundation.http.EntityIdJsonModule;
import io.lisops.foundation.persistence.id.SnowflakeIds;
import java.sql.DriverManager;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.aop.support.AopUtils;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionTemplate;

/** 真实PG与正式服务事务共同验证巡检占位，不把排队任务伪装为已终止任务。 */
@EnabledIfEnvironmentVariable(named="LISOPS_TEST_DB_URL",matches=".+")
class ScheduledPlanOverlapIntegrationTest {
    private final String schema="p06_schedule_overlap_"+UUID.randomUUID().toString().replace("-","");
    private final String generation="g".repeat(43);
    private final Instant base=Instant.now().truncatedTo(ChronoUnit.MINUTES).minusSeconds(180);
    private final AtomicReference<Instant> now=new AtomicReference<>(base);
    private HikariDataSource pool;
    private JdbcTemplate jdbc;
    private AnnotationConfigApplicationContext context;
    private TransactionTemplate transactions;
    private TaskRepository tasks;
    private ScheduleRepository plans;
    private ScheduledPlanDispatcher dispatcher;
    private ZonedOccurrenceResolver occurrences;

    /** 复用正式迁移、运行角色与MyBatis装配，仅外部授权和可信代际使用受控替身。 */
    @BeforeEach void setUp() throws Exception {
        try(var connection=DriverManager.getConnection(required("LISOPS_TEST_DB_URL"),required("LISOPS_TEST_DB_MIGRATION_USERNAME"),required("LISOPS_TEST_DB_MIGRATION_PASSWORD"));var sql=connection.createStatement()) {
            sql.execute("CREATE SCHEMA "+schema);sql.execute("GRANT USAGE ON SCHEMA "+schema+" TO "+runtimeRole());
            sql.execute("ALTER DEFAULT PRIVILEGES IN SCHEMA "+schema+" GRANT SELECT,INSERT,UPDATE,DELETE ON TABLES TO "+runtimeRole());
        }
        Flyway.configure().dataSource(required("LISOPS_TEST_DB_URL"),required("LISOPS_TEST_DB_MIGRATION_USERNAME"),required("LISOPS_TEST_DB_MIGRATION_PASSWORD"))
                .schemas(schema).defaultSchema(schema).load().migrate();
        var configuration=new HikariConfig();configuration.setJdbcUrl(required("LISOPS_TEST_DB_URL"));configuration.setSchema(schema);
        configuration.setUsername(runtimeRole());configuration.setPassword(required("LISOPS_TEST_DB_PASSWORD"));configuration.setMaximumPoolSize(4);
        pool=new HikariDataSource(configuration);jdbc=MybatisPersistenceTestSupport.jdbc(pool);
        context=new AnnotationConfigApplicationContext();context.register(TransactionConfiguration.class);
        context.registerBean(JdbcTemplate.class,()->jdbc);
        context.registerBean(SnowflakeIds.class,()->new SnowflakeIds(pool),definition->definition.setDestroyMethodName("close"));
        var clock=mock(Clock.class);when(clock.instant()).thenAnswer(invocation->now.get());context.registerBean(Clock.class,()->clock);
        var mappings=MybatisPersistenceTestSupport.sqlSession(pool,TaskMapper.class,ScheduleMapper.class,AuditMapper.class);
        context.registerBean(TaskMapper.class,()->mappings.getMapper(TaskMapper.class));
        context.registerBean(ScheduleMapper.class,()->mappings.getMapper(ScheduleMapper.class));
        context.registerBean(AuditMapper.class,()->mappings.getMapper(AuditMapper.class));
        context.registerBean(ObjectMapper.class,()->new ObjectMapper().findAndRegisterModules().registerModule(new EntityIdJsonModule()));
        var recovery=mock(TaskRecoveryGuard.class);when(recovery.currentGeneration()).thenReturn(generation);
        context.registerBean(TaskRecoveryGuard.class,()->recovery);
        context.registerBean(BackgroundAuthorization.class,()->mock(BackgroundAuthorization.class));
        context.registerBean(TaskAgentAccess.class,()->mock(TaskAgentAccess.class));
        context.register(TaskRepository.class,ScheduleRepository.class,AuditRepository.class,AuditWriterImpl.class,
                TaskCommandPolicy.class,TaskIntentServiceImpl.class,QuartzSixFieldValidator.class,ZonedOccurrenceResolver.class,ScheduledPlanDispatcherImpl.class);
        context.refresh();transactions=new TransactionTemplate(context.getBean(PlatformTransactionManager.class));
        tasks=context.getBean(TaskRepository.class);plans=context.getBean(ScheduleRepository.class);
        dispatcher=context.getBean(ScheduledPlanDispatcher.class);occurrences=context.getBean(ZonedOccurrenceResolver.class);
        assertThat(AopUtils.isAopProxy(dispatcher)).isTrue();assertThat(AopUtils.isAopProxy(context.getBean(TaskIntentService.class))).isTrue();
    }

    /** 关闭事务上下文和连接后，只清除本测试创建的随机schema。 */
    @AfterEach void tearDown() throws Exception {
        if(context!=null)context.close();if(pool!=null)pool.close();
        try(var connection=DriverManager.getConnection(required("LISOPS_TEST_DB_URL"),required("LISOPS_TEST_DB_MIGRATION_USERNAME"),required("LISOPS_TEST_DB_MIGRATION_PASSWORD"));var sql=connection.createStatement()) {
            sql.execute("DROP SCHEMA IF EXISTS "+schema+" CASCADE");
        }
    }

    /** 直接到期判断不能释放QUEUED、RUNNING或未知终态，也不能多写任务和消息意图。 */
    @Test void dispatchPreservesUnfinishedAndUnconfirmedReservations() { assertBlockedReservations(false); }

    /** 后台恢复扫描不能提前清空占位，随后到期仍应保存重叠跳过。 */
    @Test void reconcilePreservesUnfinishedAndUnconfirmedReservations() { assertBlockedReservations(true); }

    /** 已确认的四种终态在到期事务中可以释放原占位，并创建唯一后续任务。 */
    @Test void dispatchReplacesOnlyConfirmedTerminalReservations() { assertConfirmedReservations(false); }

    /** 后台恢复扫描可幂等清理已确认终态，后续到期不再被原任务阻挡。 */
    @Test void reconcileReleasesOnlyConfirmedTerminalReservations() { assertConfirmedReservations(true); }

    /** 每个状态独立创建正式QUEUED任务，保留初始released=true来暴露原缺陷。 */
    private void assertBlockedReservations(boolean reconcileFirst) {
        for(var scenario:List.of(new Scenario(TaskStatus.QUEUED,true,false),new Scenario(TaskStatus.RUNNING,false,false),
                new Scenario(TaskStatus.TIMED_OUT,false,true),new Scenario(TaskStatus.TIMED_OUT,true,true))) {
            now.set(base);var planId=seed();dispatch(planId);var originalId=taskId(planId);
            assertThat(tasks.find(originalId).status()).isEqualTo(TaskStatus.QUEUED);
            assertThat(tasks.find(originalId).executionReleased()).isTrue();
            changeState(originalId,scenario);var original=tasks.find(originalId);var active=active(planId);
            if(reconcileFirst) { for(int scan=0;scan<3;scan++)dispatcher.reconcileActive();assertThat(active(planId)).isEqualTo(active); }
            now.set(base.plusSeconds(60));dispatch(planId);
            assertThat(active(planId)).isEqualTo(active);assertThat(tasks.find(originalId)).isEqualTo(original);
            assertThat(runOutcomes(planId)).containsExactly("CREATED","SKIPPED_OVERLAP");assertCounts(planId,1);
        }
    }

    /** 可信终态保留原任务及来源，仅允许新UTC触发占据新任务的活动位置。 */
    private void assertConfirmedReservations(boolean reconcileFirst) {
        for(var status:List.of(TaskStatus.SUCCEEDED,TaskStatus.FAILED,TaskStatus.TIMED_OUT,TaskStatus.CANCELLED)) {
            now.set(base);var planId=seed();dispatch(planId);var originalId=taskId(planId);
            changeState(originalId,new Scenario(status,true,false));var original=tasks.find(originalId);
            if(reconcileFirst) { dispatcher.reconcileActive();dispatcher.reconcileActive();assertThat(active(planId)).isEmpty(); }
            now.set(base.plusSeconds(60));dispatch(planId);
            assertThat(tasks.find(originalId)).isEqualTo(original);assertThat(runOutcomes(planId)).containsExactly("CREATED","CREATED");
            assertCounts(planId,2);assertThat(active(planId)).hasSize(1);
            assertThat(active(planId).getFirst().get("task_id")).isNotEqualTo(originalId.value());
        }
    }

    /** 生成有效窗口审批和正式目录摘要，数据库时间与固定业务时间均在批准窗口内。 */
    private EntityId seed() {
        var owner=tasks.nextId();var host=tasks.nextId();var id=plans.nextIdentity();var command=new TaskCommandPolicy().snapshot("id",Map.of(),30);
        var configuration=new ScheduleDtos.Configuration("巡检重叠回归",Set.of(host),"id",command.parameters(),30,"0 * * * * ?","UTC",occurrences.tzdbVersion("UTC"),
                ScheduleDtos.MisfirePolicy.SKIP,ScheduleDtos.OverlapPolicy.SKIP,ScheduleDtos.ApprovalPolicy.FIXED_PLAN_WINDOW);
        String hash="a".repeat(64);transactions.executeWithoutResult(transaction->{
            plans.insert(new ScheduleRows.Write(id,owner,plans.encode(configuration),0,hash,command.catalogVersion(),command.commandHash(),generation,base));
            plans.approve(new ScheduleRows.Approval(plans.nextIdentity(),id,0,hash,"FIXED_PLAN_WINDOW",tasks.nextId(),generation,
                    base.minusSeconds(60),base.plusSeconds(86340),base.plusSeconds(86340),null,null,null));
        });
        jdbc.update("UPDATE schedule_plan SET enabled=true WHERE id=?",id);return id;
    }

    /** 通过正式领取与派发代理处理当前计划，保留PG租约、栅栏及事务约束。 */
    private void dispatch(EntityId planId) {
        var lease=dispatcher.claim().stream().filter(candidate->candidate.planId().equals(planId)).findFirst().orElseThrow();
        dispatcher.dispatch(lease);
    }

    /** 通过已有合法状态边建立测试状态，不改写生产QUEUED的原始释放标记。 */
    private void changeState(EntityId taskId,Scenario scenario) {
        if(scenario.status()==TaskStatus.QUEUED)return;
        transactions.executeWithoutResult(transaction->{
            if(scenario.status()!=TaskStatus.CANCELLED) {
                tasks.change(tasks.find(taskId),Map.of("status",TaskStatus.DISPATCHED,"executionReleased",false,"agentId",tasks.nextId(),"connectionEpoch",1L));
                tasks.change(tasks.find(taskId),Map.of("status",TaskStatus.RUNNING));
            }
            if(scenario.status()==TaskStatus.RUNNING)return;
            tasks.change(tasks.find(taskId),Map.of("status",scenario.status(),"executionReleased",scenario.released(),"requiresManualReview",scenario.manualReview()));
        });
    }

    /** 新计划首次触发必须只生成一条可继续跟踪的任务。 */
    private EntityId taskId(EntityId planId) { return new EntityId(jdbc.queryForObject("SELECT id FROM tasks WHERE source_plan_id=?",Long.class,planId)); }

    /** 比较完整活动行，避免仅用计数掩盖占位被换写。 */
    private List<Map<String,Object>> active(EntityId planId) { return jdbc.queryForList("SELECT * FROM schedule_active_run WHERE plan_id=?",planId); }

    /** 原始UTC有序触发决策需保留第一次创建和下一次重叠或创建事实。 */
    private List<String> runOutcomes(EntityId planId) { return jdbc.queryForList("SELECT outcome FROM scheduled_run WHERE plan_id=? ORDER BY scheduled_at_utc",String.class,planId); }

    /** 任务与持久消息意图一一对应，不能在重叠分支静默积压消息。 */
    private void assertCounts(EntityId planId,long expected) {
        assertThat(jdbc.queryForObject("SELECT count(*) FROM tasks WHERE source_plan_id=?",Long.class,planId)).isEqualTo(expected);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM task_outbox o JOIN tasks t ON t.id=o.task_id WHERE t.source_plan_id=?",Long.class,planId)).isEqualTo(expected);
    }

    /** 只使用显式注入的测试配置，不回退连接到默认环境。 */
    private static String required(String name) {
        String setting=System.getenv(name);if(setting==null||setting.isBlank())throw new IllegalStateException("缺少测试配置 "+name);return setting;
    }

    /** 运行角色在拼入DDL前严格限制为数据库标识符。 */
    private static String runtimeRole() {
        String role=required("LISOPS_TEST_DB_USERNAME");if(!role.matches("[a-z_][a-z0-9_]{0,62}"))throw new IllegalStateException("隔离数据库角色编码不合法");return role;
    }

    /** 明确区分任务状态、执行释放与人工复核事实。 */
    private record Scenario(TaskStatus status,boolean released,boolean manualReview) {}

    /** 复用标准Spring事务代理，验证正式服务之间MANDATORY与REQUIRED的真实边界。 */
    @Configuration(proxyBeanMethods=false) @EnableTransactionManagement
    static class TransactionConfiguration {
        /** 隔离运行数据源与正式MyBatis映射共享同一事务管理器。 */
        @Bean PlatformTransactionManager transactions(JdbcTemplate jdbc) { return new DataSourceTransactionManager(jdbc.getDataSource()); }
    }
}
