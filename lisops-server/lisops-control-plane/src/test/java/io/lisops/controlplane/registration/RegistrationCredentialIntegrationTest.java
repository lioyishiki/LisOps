package io.lisops.controlplane.registration;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.lisops.contracts.EntityId;
import io.lisops.controlplane.audit.mapper.AuditMapper;
import io.lisops.controlplane.audit.repository.AuditRepository;
import io.lisops.controlplane.audit.service.impl.AuditWriterImpl;
import io.lisops.controlplane.identity.dto.IdentityDtos;
import io.lisops.controlplane.identity.service.SecurityAccess;
import io.lisops.controlplane.registration.mapper.RegistrationCredentialMapper;
import io.lisops.controlplane.registration.repository.RegistrationCredentialRepository;
import io.lisops.controlplane.registration.service.RegistrationCredentialConsumer;
import io.lisops.controlplane.registration.service.RegistrationCredentialService;
import io.lisops.controlplane.registration.service.impl.RegistrationCredentialConsumerImpl;
import io.lisops.controlplane.registration.service.impl.RegistrationCredentialServiceImpl;
import io.lisops.controlplane.registration.validation.RegistrationCredentialParser;
import io.lisops.controlplane.support.MybatisPersistenceTestSupport;
import io.lisops.foundation.http.ApiException;
import io.lisops.foundation.persistence.id.SnowflakeIds;
import io.lisops.foundation.security.SecuritySecrets;
import io.lisops.foundation.security.TrustedRecovery;
import java.sql.Connection;
import java.sql.DriverManager;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import static io.lisops.controlplane.support.TestEntityIds.nextId;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 验证一次性注册消费、撤销与审计在真实数据库中的并发和回滚约束。 */
class RegistrationCredentialIntegrationTest {
    private final String generation = SecuritySecrets.randomToken();
    private final EntityId userId = nextId();
    private final EntityId hostId = nextId();
    private final Instant now = Instant.now().minusSeconds(1).truncatedTo(java.time.temporal.ChronoUnit.MICROS);
    private String schema;
    private HikariDataSource runtime;
    private JdbcTemplate jdbc;
    private AnnotationConfigApplicationContext context;
    private SecurityAccess access;

    /**
     * 创建随机隔离 schema、迁移结构并植入拥有签发授权的测试资产。
     *
     * @throws Exception 隔离数据库或并发凭证消费、撤销测试任务执行失败
     */
    @BeforeEach void createIsolatedSchema() throws Exception {
        schema = "p03_" + UUID.randomUUID().toString().replace("-", "");
        try (Connection migration = migrationConnection(); var statement = migration.createStatement()) {
            statement.execute("CREATE SCHEMA " + schema);
            statement.execute("GRANT USAGE ON SCHEMA " + schema + " TO " + runtimeUsername());
            statement.execute("ALTER DEFAULT PRIVILEGES IN SCHEMA " + schema
                    + " GRANT SELECT, INSERT, UPDATE, DELETE ON TABLES TO " + runtimeUsername());
        }
        Flyway.configure().dataSource(required("LISOPS_TEST_DB_URL"), required("LISOPS_TEST_DB_MIGRATION_USERNAME"),
                required("LISOPS_TEST_DB_MIGRATION_PASSWORD")).schemas(schema).defaultSchema(schema).load().migrate();
        runtime = runtimePool();
        jdbc = MybatisPersistenceTestSupport.jdbc(runtime);
        seedAssets();
        configureTransactions();
    }

    /**
     * 关闭事务上下文和连接池，仅删除本次测试 schema。
     *
     * @throws Exception 隔离数据库或并发凭证消费、撤销测试任务执行失败
     */
    @AfterEach void removeIsolatedSchema() throws Exception {
        if (context != null) context.close();
        if (runtime != null) runtime.close();
        if (schema == null) return;
        try (Connection migration = migrationConnection(); var statement = migration.createStatement()) {
            statement.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
        }
    }

    /**
     * 装配真实数据库事务、固定时钟及可控恢复和权限依赖。
     *
     * @throws Exception 解析真实 MyBatis 映射或创建注册凭据事务上下文失败
     */
    private void configureTransactions() throws Exception {
        context = new AnnotationConfigApplicationContext();
        context.getEnvironment().getPropertySources().addFirst(new org.springframework.core.env.MapPropertySource(
                "isolated-role", java.util.Map.of("lisops.role", "control-plane")));
        context.registerBean(SnowflakeIds.class,()->new SnowflakeIds(runtime),definition->definition.setDestroyMethodName("close"));
        context.register(TransactionConfiguration.class);
        context.registerBean(JdbcTemplate.class, () -> jdbc);
        var mappings=MybatisPersistenceTestSupport.sqlSession(runtime,RegistrationCredentialMapper.class,AuditMapper.class);
        context.registerBean(RegistrationCredentialMapper.class, () -> mappings.getMapper(RegistrationCredentialMapper.class));
        context.registerBean(AuditMapper.class, () -> mappings.getMapper(AuditMapper.class));
        context.registerBean(Clock.class, () -> Clock.fixed(now, ZoneOffset.UTC));
        var recovery = mock(TrustedRecovery.class);
        when(recovery.current()).thenReturn(new TrustedRecovery.Current(generation, 1));
        context.registerBean(TrustedRecovery.class, () -> recovery);
        access = mock(SecurityAccess.class);
        when(access.current()).thenReturn(new IdentityDtos.Principal(userId, "testuser", Set.of("credential:read", "credential:revoke"), generation));
        context.registerBean(SecurityAccess.class, () -> access);
        context.register(AuditRepository.class,AuditWriterImpl.class, RegistrationCredentialRepository.class, RegistrationCredentialConsumerImpl.class,
                RegistrationCredentialServiceImpl.class);
        context.refresh();
    }

    /**
     * 验证十个并发消费者只有一次成功，绑定和审计各一条且不擅自登记探针状态。
     *
     * @throws Exception 隔离数据库或并发凭证消费、撤销测试任务执行失败
     */
    @Test void tenConsumersProduceExactlyOneBindingAndOneAudit() throws Exception {
        String credential = issuedCredential(now.plusSeconds(600));
        var consumer = context.getBean(RegistrationCredentialConsumer.class);
        var start = new CountDownLatch(1);
        var successes = new AtomicInteger();
        var rejections = new AtomicInteger();
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var calls = java.util.stream.IntStream.range(0, 10).mapToObj(index -> threads.submit(() -> {
                start.await();
                try { consumer.consume(hostId, credential); successes.incrementAndGet(); }
                catch (ApiException rejected) { rejections.incrementAndGet(); }
                return true;
            })).toList();
            start.countDown();
            for (var call : calls) call.get(15, TimeUnit.SECONDS);
        }
        assertThat(successes.get()).isEqualTo(1);
        assertThat(rejections.get()).isEqualTo(9);
        assertThat(count("registration_bindings")).isEqualTo(1);
        assertThat(count("audit_events")).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT registration_status FROM hosts WHERE id=?", String.class, hostId)).isEqualTo("UNREGISTERED");
    }

    /**
     * 注入绑定失败，验证凭证消费与审计回滚后仍能成功重试。
     *
     * @throws Exception 隔离数据库或并发凭证消费、撤销测试任务执行失败
     */
    @Test void bindingFailureRollsBackCredentialConsumptionAndAllowsRetry() throws Exception {
        String credential = issuedCredential(now.plusSeconds(600));
        try (Connection migration = migrationConnection(); var statement = migration.createStatement()) {
            statement.execute("ALTER TABLE " + schema + ".registration_bindings ADD CONSTRAINT injected_failure CHECK(false) NOT VALID");
        }
        var consumer = context.getBean(RegistrationCredentialConsumer.class);
        assertThatThrownBy(() -> consumer.consume(hostId, credential)).isInstanceOf(DataAccessException.class);
        assertThat(jdbc.queryForObject("SELECT status FROM registration_credentials", String.class)).isEqualTo("ISSUED");
        assertThat(count("registration_bindings")).isZero();
        assertThat(count("audit_events")).isZero();
        try (Connection migration = migrationConnection(); var statement = migration.createStatement()) {
            statement.execute("ALTER TABLE " + schema + ".registration_bindings DROP CONSTRAINT injected_failure");
        }
        consumer.consume(hostId, credential);
        assertThat(count("registration_bindings")).isEqualTo(1);
    }

    /** 验证旧代际、错误主机、秘密篡改和过期凭证均不产生绑定或成功审计。 */
    @Test void oldGenerationWrongHostTamperingAndExpiredInputsLeaveNoBinding() {
        String valid = issuedCredential(now.plusSeconds(600));
        var consumer = context.getBean(RegistrationCredentialConsumer.class);
        String old = valid.replace(generation, SecuritySecrets.randomToken());
        String tampered = valid.substring(0, valid.lastIndexOf('.') + 1) + SecuritySecrets.randomToken();
        for (String submitted : List.of(old, tampered)) {
            assertThatThrownBy(() -> consumer.consume(hostId, submitted)).isInstanceOf(ApiException.class);
        }
        assertThatThrownBy(() -> consumer.consume(nextId(), valid)).isInstanceOf(ApiException.class);
        String expired = issuedCredential(now.minusMillis(1));
        assertThatThrownBy(() -> consumer.consume(hostId, expired)).isInstanceOf(ApiException.class);
        assertThat(count("registration_bindings")).isZero();
        assertThat(count("audit_events")).isZero();
    }

    /**
     * 验证并发撤销幂等且只审计一次，已撤销状态不能被消费或改回已签发。
     *
     * @throws Exception 隔离数据库或并发凭证消费、撤销测试任务执行失败
     */
    @Test void revokedCredentialsStayTerminalAndConcurrentRevokeIsAuditedOnce() throws Exception {
        String submitted = issuedCredential(now.plusSeconds(600));
        EntityId id = RegistrationCredentialParser.parse(submitted).id();
        var service = context.getBean(RegistrationCredentialService.class);
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = threads.submit(() -> service.revoke(hostId, id));
            var second = threads.submit(() -> service.revoke(hostId, id));
            assertThat(first.get(15, TimeUnit.SECONDS).status()).isEqualTo("REVOKED");
            assertThat(second.get(15, TimeUnit.SECONDS).status()).isEqualTo("REVOKED");
        }
        assertThat(count("audit_events")).isEqualTo(1);
        assertThatThrownBy(() -> context.getBean(RegistrationCredentialConsumer.class).consume(hostId, submitted)).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> jdbc.update("UPDATE registration_credentials SET status='ISSUED',revoked_at=NULL WHERE id=?", id))
                .isInstanceOf(DataAccessException.class);
    }

    /**
     * 验证运行身份无法改删审计，新增审计失败会回滚对应凭证消费。
     *
     * @throws Exception 隔离数据库或并发凭证消费、撤销测试任务执行失败
     */
    @Test void applicationCannotUpdateDeleteOrTruncateAuditAndAuditFailureRollsBack() throws Exception {
        context.getBean(RegistrationCredentialConsumer.class).consume(hostId, issuedCredential(now.plusSeconds(600)));
        for (String mutation : List.of("UPDATE audit_events SET outcome='FAILURE'", "DELETE FROM audit_events", "TRUNCATE audit_events")) {
            assertThatThrownBy(() -> jdbc.execute(mutation)).isInstanceOf(DataAccessException.class);
        }
        assertThat(count("audit_events")).isEqualTo(1);
        try (Connection migration = migrationConnection(); var statement = migration.createStatement()) {
            statement.execute("ALTER TABLE " + schema + ".audit_events ADD CONSTRAINT reject_audit CHECK(false) NOT VALID");
        }
        String next = issuedCredential(now.plusSeconds(600));
        assertThatThrownBy(() -> context.getBean(RegistrationCredentialConsumer.class).consume(hostId, next)).isInstanceOf(DataAccessException.class);
        EntityId nextId = RegistrationCredentialParser.parse(next).id();
        assertThat(jdbc.queryForObject("SELECT status FROM registration_credentials WHERE id=?", String.class, nextId)).isEqualTo("ISSUED");
        assertThat(count("registration_bindings")).isEqualTo(1);
    }

    /**
     * 植入指定到期时间且只存摘要的测试凭证，返回规范明文供消费。
     *
     * @param expiry 测试凭证的指定到期时刻
     * @return 具备指定到期边界且数据库只存摘要的完整一次性测试凭证
     */
    private String issuedCredential(Instant expiry) {
        EntityId id = nextId();
        String secret = SecuritySecrets.randomToken();
        jdbc.update("""
                INSERT INTO registration_credentials(id,host_id,secret_digest,recovery_generation,issued_by,issued_at,expires_at)
                VALUES (?,?,?,?,?,?,?)
                """, id, hostId, SecuritySecrets.sha256(secret), generation, userId,
                java.sql.Timestamp.from(expiry.minusSeconds(600)), java.sql.Timestamp.from(expiry));
        return "lisreg2." + generation + "." + id + "." + secret;
    }

    /** 植入拥有当前代际、签发动作和显式主机授权的测试身份。 */
    private void seedAssets() {
        jdbc.update("INSERT INTO iam_users(id,username,password_hash,recovery_generation) VALUES (?,'testuser',?,?)",
                userId, "$argon2id$v=19$SYNTHETIC_HASH_NOT_USED_FOR_LOGIN", generation);
        jdbc.update("INSERT INTO hosts(id,identifier,name,address,platform) VALUES (?,'test-host','测试主机','test.invalid','LINUX')", hostId);
        jdbc.update("INSERT INTO iam_user_roles(user_id,role_id) SELECT ?,id FROM iam_roles WHERE code='OPERATOR'",userId);
        jdbc.update("INSERT INTO host_grants(id,host_id,user_id,recovery_generation,created_by) VALUES (?,?,?,?,?)",
                nextId(),hostId,userId,generation,userId);
    }

    /**
     * 创建限定隔离 schema 的运行身份连接池，以真实数据库权限执行测试。
     *
     * @return 限定本测试随机 schema 的运行身份连接池
     */
    private HikariDataSource runtimePool() {
        var configuration = new HikariConfig();
        configuration.setJdbcUrl(required("LISOPS_TEST_DB_URL"));
        configuration.setUsername(required("LISOPS_TEST_DB_USERNAME"));
        configuration.setPassword(required("LISOPS_TEST_DB_PASSWORD"));
        configuration.setSchema(schema);
        configuration.setMaximumPoolSize(12);
        return new HikariDataSource(configuration);
    }

    /**
     * 统计指定隔离测试表的当前记录数。
     *
     * @param table 由测试代码指定且位于当前隔离 schema 中的表名
     * @return 当前隔离 schema 中指定测试表的记录数量
     */
    private long count(String table) {
        return jdbc.queryForObject("SELECT count(*) FROM " + table, Long.class);
    }

    /**
     * 以显式测试迁移身份建立 schema 管理连接。
     *
     * @return 使用测试迁移身份的数据库连接，调用方负责关闭
     * @throws Exception 隔离数据库或并发凭证消费、撤销测试任务执行失败
     */
    private Connection migrationConnection() throws Exception {
        return DriverManager.getConnection(required("LISOPS_TEST_DB_URL"), required("LISOPS_TEST_DB_MIGRATION_USERNAME"),
                required("LISOPS_TEST_DB_MIGRATION_PASSWORD"));
    }

    /**
     * 校验运行用户名是受限数据库标识符后用于权限授予。
     *
     * @return 通过合法标识符校验的测试运行数据库用户名
     * @throws IllegalArgumentException 测试运行数据库用户名不符合 SQL 标识符约束
     */
    private String runtimeUsername() {
        String username = required("LISOPS_TEST_DB_USERNAME");
        if (!username.matches("[a-z][a-z0-9_]{0,62}")) throw new IllegalArgumentException("Test role must be an identifier");
        return username;
    }

    /**
     * 要求测试配置存在且非空白，禁止静默连接默认基础设施。
     *
     * @param variable 必须存在且非空白的环境变量名称
     * @return 指定必需测试环境变量的原始非空白值
     * @throws IllegalStateException 用例所需的环境变量未配置或为空白
     */
    private static String required(String variable) {
        String configured = System.getenv(variable);
        if (configured == null || configured.isBlank()) throw new IllegalStateException("Missing test environment: " + variable);
        return configured;
    }

    /** 为隔离数据库测试提供真实事务管理器。 */
    @Configuration(proxyBeanMethods = false)
    @EnableTransactionManagement
    static class TransactionConfiguration {
        /**
         * 构造真实 JDBC 事务管理器，使业务与审计可统一回滚。
         *
         * @param jdbc 参与当前业务事务的 JDBC 数据库访问入口
         * @return 基于测试数据源的真实 JDBC 事务管理器
         */
        @Bean PlatformTransactionManager transactions(JdbcTemplate jdbc) {
            return new DataSourceTransactionManager(jdbc.getDataSource());
        }
    }
}
