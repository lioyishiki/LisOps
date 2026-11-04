package io.lisops.taskworker.execution.repository;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.spring.MybatisSqlSessionFactoryBean;
import io.lisops.contracts.EntityId;
import io.lisops.contracts.task.TaskTransportTypes.ClaimRequest;
import io.lisops.taskworker.execution.mapper.TaskInboxMapper;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import static org.junit.jupiter.api.Assertions.*;

/** 在隔离PG schema验证真实迁移、MyBatis返回映射、去重和租约栅栏。 */
@EnabledIfEnvironmentVariable(named="LISOPS_TEST_DB_URL", matches=".+")
class TaskInboxPersistenceIntegrationTest {
    private final String schema = "p06_inbox_" + UUID.randomUUID().toString().replace("-", "");
    private JdbcTemplate jdbc;
    private TaskInboxRepository inbox;

    /** 仅使用环境中的临时凭据创建本测试独有schema，不启动其他项目设施。 */
    @BeforeEach void setUp() throws Exception {
        String url = System.getenv("LISOPS_TEST_DB_URL");
        String username = System.getenv("LISOPS_TEST_DB_MIGRATION_USERNAME");
        String password = System.getenv("LISOPS_TEST_DB_MIGRATION_PASSWORD");
        Flyway.configure().dataSource(url, username, password).schemas(schema).defaultSchema(schema).load().migrate();
        var source = new DriverManagerDataSource(url + (url.contains("?") ? "&" : "?") + "currentSchema=" + schema, username, password);
        jdbc = new JdbcTemplate(source);
        var configuration = new MybatisConfiguration(); configuration.setMapUnderscoreToCamelCase(true);
        configuration.addMapper(TaskInboxMapper.class);
        var factory = new MybatisSqlSessionFactoryBean(); factory.setDataSource(source); factory.setConfiguration(configuration);
        var mapper = new SqlSessionTemplate(factory.getObject()).getMapper(TaskInboxMapper.class);
        inbox = new TaskInboxRepository(mapper, new DataSourceTransactionManager(source));
    }

    /** 仅删除本测试创建的schema。 */
    @AfterEach void tearDown() { if (jdbc != null) jdbc.execute("DROP SCHEMA " + schema + " CASCADE"); }

    /** 重复消费只留一条记录，身份冲突必须回滚，首次领取准确映射全部字段。 */
    @Test void durableDeduplicationAndLeaseFencing() {
        var event = event(9007199254740993L, 9007199254740994L);
        inbox.receive(event); inbox.receive(event);
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM task_worker_inbox", Integer.class));
        assertThrows(IllegalArgumentException.class, () -> inbox.receive(event(event.eventId().value(), 9007199254740995L)));
        var lease = inbox.claim("owner-one").getFirst();
        assertEquals(event.eventId().value(), lease.eventId()); assertEquals(event.taskId().value(), lease.taskId());
        assertEquals("g".repeat(43), lease.recoveryGeneration()); assertEquals(1, lease.leaseVersion());
        assertTrue(inbox.claim("owner-two").isEmpty());
        jdbc.update("UPDATE task_worker_inbox SET lease_owner='owner-two',lease_version=lease_version+1 WHERE event_id=?", lease.eventId());
        inbox.finish(lease, "owner-one", new TaskInboxMapper.Decision("DONE", 0, "TERMINAL", 0));
        assertEquals("PENDING", jdbc.queryForObject("SELECT status FROM task_worker_inbox", String.class));
    }

    /** 当前租约可以结束，完成记录不会因重复消息复活；过期租约只能重新领取。 */
    @Test void terminalAndExpiredLeasesDoNotReplayNewIntent() {
        var event = event(9007199254740993L, 9007199254740994L); inbox.receive(event);
        var lease = inbox.claim("owner-one").getFirst();
        jdbc.update("UPDATE task_worker_inbox SET lease_until=CURRENT_TIMESTAMP-INTERVAL '1 second'");
        inbox.finish(lease, "owner-one", new TaskInboxMapper.Decision("DONE", 0, "TERMINAL", 0));
        assertEquals("PENDING", jdbc.queryForObject("SELECT status FROM task_worker_inbox", String.class));
        var nextLease = inbox.claim("owner-two").getFirst(); assertEquals(2, nextLease.leaseVersion());
        inbox.finish(nextLease, "owner-two", new TaskInboxMapper.Decision("DONE", 0, "TERMINAL", 0));
        inbox.receive(event); assertTrue(inbox.claim("owner-three").isEmpty());
    }

    /** 合成无凭据、正BIGINT身份的事件。 @param eventId 稳定事件主键 @param taskId 任务主键 @return 合成事件 */
    private ClaimRequest event(long eventId, long taskId) { return new ClaimRequest(new EntityId(eventId), new EntityId(taskId), "g".repeat(43)); }
}
