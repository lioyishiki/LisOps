package io.lisops.controlplane.schedule;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.lisops.contracts.EntityId;
import io.lisops.controlplane.schedule.dto.ScheduleRows;
import io.lisops.controlplane.schedule.mapper.ScheduleMapper;
import io.lisops.controlplane.schedule.repository.ScheduleRepository;
import io.lisops.controlplane.support.MybatisPersistenceTestSupport;
import io.lisops.foundation.http.ApiException;
import io.lisops.foundation.persistence.id.SnowflakeIds;
import java.sql.DriverManager;
import java.time.Instant;
import java.util.HashSet;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 真实PG定向验证唯一键、租约栅栏和回滚，所有数据只在随机隔离schema。 */
@EnabledIfEnvironmentVariable(named="LISOPS_TEST_DB_URL",matches=".+")
class SchedulePersistenceIntegrationTest {
    private String schema;
    private HikariDataSource pool;
    private SnowflakeIds ids;
    private JdbcTemplate jdbc;
    private ScheduleRepository plans;
    private ScheduleMapper mapper;
    private TransactionTemplate transaction;
    private final String generation="current-schedule-generation";
    private final String hash="a".repeat(64);

    /** 复用现有测试身份与迁移，只为本次随机schema创建运行时连接池。 */
    @BeforeEach void prepare() throws Exception {
        schema="p06_schedule_"+UUID.randomUUID().toString().replace("-","");
        try (var connection=DriverManager.getConnection(required("LISOPS_TEST_DB_URL"),required("LISOPS_TEST_DB_MIGRATION_USERNAME"),required("LISOPS_TEST_DB_MIGRATION_PASSWORD")); var sql=connection.createStatement()) {
            sql.execute("CREATE SCHEMA "+schema);
            sql.execute("GRANT USAGE ON SCHEMA "+schema+" TO "+runtimeRole());
            sql.execute("ALTER DEFAULT PRIVILEGES IN SCHEMA "+schema+" GRANT SELECT,INSERT,UPDATE,DELETE ON TABLES TO "+runtimeRole());
        }
        Flyway.configure().dataSource(required("LISOPS_TEST_DB_URL"),required("LISOPS_TEST_DB_MIGRATION_USERNAME"),required("LISOPS_TEST_DB_MIGRATION_PASSWORD"))
                .schemas(schema).defaultSchema(schema).load().migrate();
        var configuration=new HikariConfig(); configuration.setJdbcUrl(required("LISOPS_TEST_DB_URL")); configuration.setUsername(runtimeRole());
        configuration.setPassword(required("LISOPS_TEST_DB_PASSWORD")); configuration.setSchema(schema); configuration.setMaximumPoolSize(4);
        pool=new HikariDataSource(configuration); jdbc=MybatisPersistenceTestSupport.jdbc(pool);
        mapper=MybatisPersistenceTestSupport.sqlSession(pool,ScheduleMapper.class).getMapper(ScheduleMapper.class);
        ids=new SnowflakeIds(pool); plans=new ScheduleRepository(mapper,new ObjectMapper(),ids);
        transaction=new TransactionTemplate(new DataSourceTransactionManager(pool));
    }
    /** 关闭租约供号和连接后，仅清理本测试创建的随机schema。 */
    @AfterEach void cleanup() throws Exception {
        if (ids!=null) ids.close(); if (pool!=null) pool.close();
        if (schema!=null) try (var connection=DriverManager.getConnection(required("LISOPS_TEST_DB_URL"),required("LISOPS_TEST_DB_MIGRATION_USERNAME"),required("LISOPS_TEST_DB_MIGRATION_PASSWORD"));var sql=connection.createStatement()) {
            sql.execute("DROP SCHEMA IF EXISTS "+schema+" CASCADE");
        }
    }
    /** 两个调度者并发领取不会拿到同一个计划，失效租约不能提交水位。 */
    @Test void competingClaimsAndExpiredFenceAreExclusive() throws Exception {
        for (int count=0;count<10;count++) seed();
        var start=new CountDownLatch(1);
        try (var executors=Executors.newFixedThreadPool(2)) {
            var first=executors.submit(() -> { start.await(); return transaction.execute(status -> plans.claim(new ScheduleRows.Claim(generation,"first",100))); });
            var second=executors.submit(() -> { start.await(); return transaction.execute(status -> plans.claim(new ScheduleRows.Claim(generation,"second",100))); });
            start.countDown(); var a=first.get(10,TimeUnit.SECONDS); var b=second.get(10,TimeUnit.SECONDS);
            var combined=new HashSet<EntityId>(); a.forEach(plan -> assertThat(combined.add(plan.id())).isTrue());
            b.forEach(plan -> assertThat(combined.add(plan.id())).isTrue()); assertThat(combined).hasSize(10);
            var original=a.isEmpty()?b.getFirst():a.getFirst(); var stale=lease(original);
            jdbc.update("UPDATE schedule_plan SET lease_until=CURRENT_TIMESTAMP-INTERVAL '1 second' WHERE id=?",original.id().value());
            var taken=transaction.execute(status -> plans.claim(new ScheduleRows.Claim(generation,"replacement",100)));
            assertThat(taken).hasSize(1); assertThat(taken.getFirst().fencingToken()).isGreaterThan(original.fencingToken());
            transaction.executeWithoutResult(status -> assertThat(plans.lockLease(stale)).isNull());
            assertThatThrownBy(() -> transaction.executeWithoutResult(status -> plans.advance(stale,Instant.now(),null))).isInstanceOf(ApiException.class);
        }
    }
    /** 唯一触发键不包含版本；不同主机可独立保存，失败事务不遗留触发或占位。 */
    @Test void uniqueUtcSurvivesVersionChangesAndTransactionsRollback() {
        EntityId planId=seed(); Instant scheduled=Instant.now().minusSeconds(10);
        var first=run(planId,0,new EntityId(11),scheduled);
        transaction.executeWithoutResult(status -> assertThat(plans.run(first)).isTrue());
        transaction.executeWithoutResult(status -> assertThat(plans.run(run(planId,1,new EntityId(11),scheduled))).isFalse());
        transaction.executeWithoutResult(status -> assertThat(plans.run(run(planId,1,new EntityId(12),scheduled))).isTrue());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM scheduled_run WHERE plan_id=?",Long.class,planId.value())).isEqualTo(2);
        var rolledBack=run(planId,1,new EntityId(13),scheduled);
        assertThatThrownBy(() -> transaction.executeWithoutResult(status -> {
            plans.run(rolledBack); plans.reserve(new ScheduleRows.Active(planId,rolledBack.hostId(),rolledBack.id(),new EntityId(99)));
            throw new IllegalStateException("定向事务回滚夹具");
        })).isInstanceOf(IllegalStateException.class);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM schedule_active_run",Long.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM scheduled_run WHERE id=?",Long.class,rolledBack.id().value())).isZero();
    }
    /** 同计划主机占位唯一，原任务释放不会删除后来任务的占位。 */
    @Test void activeSlotsAndImmutableRevisionsPreserveTheirBoundaries() {
        EntityId planId=seed();
        var active=new ScheduleRows.Active(planId,new EntityId(11),plans.nextIdentity(),plans.nextIdentity());
        transaction.executeWithoutResult(status -> plans.reserve(active));
        assertThatThrownBy(() -> transaction.executeWithoutResult(status -> plans.reserve(new ScheduleRows.Active(planId,active.hostId(),plans.nextIdentity(),plans.nextIdentity())))).isInstanceOf(ApiException.class);
        transaction.executeWithoutResult(status -> plans.release(new ScheduleRows.Active(planId,active.hostId(),active.runId(),new EntityId(1))));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM schedule_active_run",Long.class)).isEqualTo(1);
        transaction.executeWithoutResult(status -> plans.release(active));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM schedule_active_run",Long.class)).isZero();
        assertThatThrownBy(() -> jdbc.update("DELETE FROM schedule_plan_revision WHERE plan_id=?",planId.value())).isInstanceOf(org.springframework.dao.DataAccessException.class);
    }
    /** 原代际计划只隔离，不领取、不改代际或重放。 */
    @Test void oldGenerationCannotBeClaimedOrRewritten() {
        EntityId id=seed(); jdbc.update("UPDATE schedule_plan SET recovery_generation='old-generation' WHERE id=?",id.value());
        transaction.executeWithoutResult(status -> { plans.isolate(generation); assertThat(plans.claim(new ScheduleRows.Claim(generation,"current",100))).isEmpty(); });
        assertThat(jdbc.queryForObject("SELECT recovery_generation FROM schedule_plan WHERE id=?",String.class,id.value())).isEqualTo("old-generation");
        assertThat(jdbc.queryForObject("SELECT blocked_reason FROM schedule_plan WHERE id=?",String.class,id.value())).isEqualTo("RECOVERY_GENERATION_MISMATCH");
    }
    /** 普通应用角色不能改写许可内容或触发来源，只能追加一次关联、消耗和撤销。 */
    @Test void approvalAndRunSourcesCannotBeRewrittenByRuntimeRole() {
        EntityId planId=seed(),approvalId=plans.nextIdentity(),taskId=plans.nextIdentity(); Instant scheduled=Instant.now();
        var approval=new ScheduleRows.Approval(approvalId,planId,0,hash,"EACH_RUN",new EntityId(12),generation,
                scheduled.minusSeconds(60),scheduled.plusSeconds(120),scheduled.plusSeconds(120),scheduled,null,null);
        var run=new ScheduleRows.Run(plans.nextIdentity(),planId,0,new EntityId(11),scheduled,scheduled,"CREATED","APPROVED_TRIGGER",null,0,hash,generation);
        transaction.executeWithoutResult(status -> { plans.approve(approval); plans.run(run); plans.attachTask(run.id(),taskId,approvalId); plans.consume(approval); });
        assertThat(jdbc.queryForObject("SELECT task_id FROM scheduled_run WHERE id=?",Long.class,run.id().value())).isEqualTo(taskId.value());
        assertThatThrownBy(() -> jdbc.update("UPDATE scheduled_run SET plan_version=1 WHERE id=?",run.id().value())).isInstanceOf(org.springframework.dao.DataAccessException.class);
        assertThatThrownBy(() -> jdbc.update("UPDATE scheduled_run SET task_id=99 WHERE id=?",run.id().value())).isInstanceOf(org.springframework.dao.DataAccessException.class);
        assertThatThrownBy(() -> jdbc.update("DELETE FROM scheduled_run WHERE id=?",run.id().value())).isInstanceOf(org.springframework.dao.DataAccessException.class);
        assertThatThrownBy(() -> jdbc.update("UPDATE schedule_approval SET approved_by=99 WHERE id=?",approvalId.value())).isInstanceOf(org.springframework.dao.DataAccessException.class);
        assertThatThrownBy(() -> jdbc.update("UPDATE schedule_approval SET consumed_at=NULL WHERE id=?",approvalId.value())).isInstanceOf(org.springframework.dao.DataAccessException.class);
        jdbc.update("UPDATE schedule_approval SET revoked_at=window_start WHERE id=?",approvalId.value());
        assertThatThrownBy(() -> jdbc.update("UPDATE schedule_approval SET revoked_at=NULL WHERE id=?",approvalId.value())).isInstanceOf(org.springframework.dao.DataAccessException.class);
        assertThatThrownBy(() -> jdbc.update("DELETE FROM schedule_approval WHERE id=?",approvalId.value())).isInstanceOf(org.springframework.dao.DataAccessException.class);
    }
    /** 新节点只能接受已有集群版本，不能通过首次轮询覆盖旧版本登记。 */
    @Test void clusterTzdbPinRejectsAutomaticOverwrite() {
        transaction.executeWithoutResult(status -> plans.requireClusterTzdb("2026a"));
        transaction.executeWithoutResult(status -> plans.requireClusterTzdb("2026a"));
        assertThatThrownBy(() -> transaction.executeWithoutResult(status -> plans.requireClusterTzdb("2026b"))).isInstanceOf(ApiException.class);
        assertThat(jdbc.queryForObject("SELECT tzdb_version FROM schedule_runtime_metadata WHERE singleton_id=1",String.class)).isEqualTo("2026a");
    }
    /** 最小数据库夹具不伪造业务授权，不触发真实主机操作。 */
    private EntityId seed() {
        EntityId id=plans.nextIdentity();
        var write=new ScheduleRows.Write(id,new EntityId(10),"{\"hostIds\":[\"11\"]}",0,hash,1,hash,generation,Instant.now().minusSeconds(60));
        transaction.executeWithoutResult(status -> plans.insert(write));
        jdbc.update("UPDATE schedule_plan SET enabled=true WHERE id=?",id.value()); return id;
    }
    /** 产生只作用于隔离schema的不可变触发事实。 */
    private ScheduleRows.Run run(EntityId plan,long version,EntityId host,Instant scheduled) {
        return new ScheduleRows.Run(plans.nextIdentity(),plan,version,host,scheduled,Instant.now(),"SKIPPED_MISFIRE","MISFIRE_SKIPPED",null,1,hash,generation);
    }
    /** 原始栅栏完整绑定租约，不使用Redis或内存锁代替。 */
    private ScheduleRows.Lease lease(ScheduleRows.Plan plan) { return new ScheduleRows.Lease(plan.id(),plan.version(),plan.recoveryGeneration(),plan.leaseOwner(),plan.fencingToken()); }
    /** 数据库角色仅从进程取得，标识符在拼入DDL前严格约束。 */
    private String runtimeRole() {
        String role=required("LISOPS_TEST_DB_USERNAME");
        if (!role.matches("[a-z_][a-z0-9_]{0,62}")) throw new IllegalStateException("隔离数据库角色编码不合法"); return role;
    }
    /** 不在异常或日志中输出凭据内容。 */
    private String required(String name) {
        String configured=System.getenv(name); if (configured==null || configured.isBlank()) throw new IllegalStateException(name+"未配置"); return configured;
    }
}
