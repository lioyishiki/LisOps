package io.lisops.controlplane.identity;

import cn.dev33.satoken.SaManager;
import cn.dev33.satoken.config.SaTokenConfig;
import cn.dev33.satoken.dao.SaTokenDao;
import cn.dev33.satoken.stp.StpLogic;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.lisops.contracts.EntityId;
import io.lisops.controlplane.audit.mapper.AuditMapper;
import io.lisops.controlplane.audit.repository.AuditRepository;
import io.lisops.controlplane.audit.service.impl.AuditWriterImpl;
import io.lisops.controlplane.identity.dto.AuthenticationTypes;
import io.lisops.controlplane.identity.dto.IdentityDtos;
import io.lisops.controlplane.identity.integration.BootstrapAdminRunner;
import io.lisops.controlplane.identity.integration.LoginRateLimiter;
import io.lisops.controlplane.identity.mapper.IdentityRoleMapper;
import io.lisops.controlplane.identity.mapper.IdentitySessionMapper;
import io.lisops.controlplane.identity.mapper.IdentityUserMapper;
import io.lisops.controlplane.identity.repository.IdentityManagementRepository;
import io.lisops.controlplane.identity.repository.IdentityRepository;
import io.lisops.controlplane.identity.service.AuthenticationService;
import io.lisops.controlplane.identity.service.BootstrapAdminService;
import io.lisops.controlplane.identity.service.IdentityManagementService;
import io.lisops.controlplane.identity.service.SecurityAccess;
import io.lisops.controlplane.identity.service.impl.AccessAudit;
import io.lisops.controlplane.identity.service.impl.AuthenticationServiceImpl;
import io.lisops.controlplane.identity.service.impl.BootstrapAdminServiceImpl;
import io.lisops.controlplane.identity.service.impl.IdentityManagementServiceImpl;
import io.lisops.controlplane.identity.service.impl.LoginDependencies;
import io.lisops.controlplane.identity.service.impl.SecurityAccessImpl;
import io.lisops.controlplane.identity.validation.LoginRejected;
import io.lisops.controlplane.identity.validation.PasswordHasher;
import io.lisops.controlplane.support.MybatisPersistenceTestSupport;
import io.lisops.foundation.config.RuntimeProperties;
import io.lisops.foundation.http.ApiException;
import io.lisops.foundation.integration.DependencyProperties;
import io.lisops.foundation.persistence.id.SnowflakeIds;
import io.lisops.foundation.security.BrowserSecurityProperties;
import io.lisops.foundation.security.BrowserSessions;
import io.lisops.foundation.security.SaTokenRedisDao;
import io.lisops.foundation.security.SecurityRedis;
import io.lisops.foundation.security.SecuritySecrets;
import io.lisops.foundation.security.TrustedRecovery;
import jakarta.servlet.http.Cookie;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.MapPropertySource;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import static io.lisops.controlplane.support.TestEntityIds.nextId;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/** 通过真实数据库与 Redis 验证身份初始化、锁定、权限变更和会话权威。 */
class IdentityPersistenceIntegrationTest {
    private static final String PASSWORD = "SYNTHETIC-password-1234";
    private EntityId adminRole;
    private EntityId operatorRole;
    private EntityId viewerRole;
    private final String generation = SecuritySecrets.randomToken();
    private final String redisEnvironment = "identity-" + UUID.randomUUID().toString().replace("-", "");
    private final AdjustableClock clock = new AdjustableClock(Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS));
    private final Set<String> issuedTokens = new HashSet<>();
    private String schema;
    private HikariDataSource runtime;
    private JdbcTemplate jdbc;
    private SecurityRedis redis;
    private BrowserSessions sessions;
    private TrustedRecovery recovery;
    private AnnotationConfigApplicationContext context;
    private SaTokenDao previousSaTokenDao;
    private java.util.Map<String, StpLogic> previousSaTokenLogics;

    /**
     * 创建并迁移独立数据库 schema，配置真实 Redis 与事务服务上下文。
     *
     * @throws Exception 隔离数据库、Redis、受限文件或认证用例准备与执行失败
     */
    @BeforeEach void configureIsolatedDatabaseAndRealRedis() throws Exception {
        previousSaTokenDao = SaManager.getSaTokenDao();
        previousSaTokenLogics = new java.util.HashMap<>(SaManager.stpLogicMap);
        schema = "identity_" + UUID.randomUUID().toString().replace("-", "");
        try (var connection = migrationConnection(); var statement = connection.createStatement()) {
            statement.execute("CREATE SCHEMA " + schema);
            statement.execute("GRANT USAGE ON SCHEMA " + schema + " TO " + runtimeUsername());
            statement.execute("ALTER DEFAULT PRIVILEGES IN SCHEMA " + schema + " GRANT SELECT, INSERT, UPDATE, DELETE ON TABLES TO " + runtimeUsername());
        }
        Flyway.configure().dataSource(required("LISOPS_TEST_DB_URL"), required("LISOPS_TEST_DB_MIGRATION_USERNAME"),
                required("LISOPS_TEST_DB_MIGRATION_PASSWORD")).schemas(schema).defaultSchema(schema).load().migrate();
        runtime = runtimePool();
        jdbc = io.lisops.controlplane.support.MybatisPersistenceTestSupport.jdbc(runtime);
        adminRole = roleId("ADMIN");
        operatorRole = roleId("OPERATOR");
        viewerRole = roleId("VIEWER");
        configureContext();
    }

    /** 即使某项清理失败也继续撤销本测试令牌并关闭连接，最后只删除本次 schema。 */
    @AfterEach void removeOnlyThisTestSchemaAndTokens() {
        RequestContextHolder.resetRequestAttributes();
        assertAll(
                () -> {
                    if (sessions != null) {
                        doCallRealMethod().when(sessions).revoke(anyString());
                        for (String token : issuedTokens) sessions.revoke(token);
                    }
                },
                () -> { if (redis != null) RedisTestNamespace.remove(redisEnvironment); },
                () -> { if (context != null) context.close(); },
                () -> { if (redis != null) closeTestConnections(); },
                () -> { if (runtime != null) runtime.close(); },
                () -> {
                    if (schema != null) try (var connection = migrationConnection(); var statement = connection.createStatement()) {
                        statement.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
                    }
                },
                () -> {
                    SaManager.setSaTokenDao(previousSaTokenDao);
                    SaManager.stpLogicMap.clear();
                    SaManager.stpLogicMap.putAll(previousSaTokenLogics);
                });
    }

    /** 验证首次管理员只创建一次，重复初始化不会覆盖账户密码或重复审计。 */
    @Test void bootstrapIsConditionalAndNeverOverwritesAnExistingAdministrator() {
        var bootstrap = context.getBean(BootstrapAdminService.class);
        assertTrue(bootstrap.initialize("admin", PASSWORD));
        String original = jdbc.queryForObject("SELECT password_hash FROM iam_users WHERE username='admin'", String.class);
        assertFalse(bootstrap.initialize("anotheradmin", "SYNTHETIC-new-password"));
        assertEquals(1L, jdbc.queryForObject("SELECT count(*) FROM iam_users", Long.class));
        assertEquals(original, jdbc.queryForObject("SELECT password_hash FROM iam_users", String.class));
        assertTrue(context.getBean(PasswordHasher.class).matches(PASSWORD, original));
        assertEquals(1L, jdbc.queryForObject("SELECT count(*) FROM iam_user_roles WHERE role_id=?", Long.class, adminRole));
        assertEquals(1L, jdbc.queryForObject("SELECT count(*) FROM audit_events WHERE action='identity:bootstrap'", Long.class));
    }

    /** 验证同一事务内的身份查询仍读取数据库变化，不复用框架的旧账户快照。 */
    @Test void authorityQueriesRefreshWithinTheSameTransaction() {
        bootstrap();
        EntityId userId = jdbc.queryForObject("SELECT id FROM iam_users WHERE username='admin'", (rs, row) -> new EntityId(rs.getLong(1)));
        var identities = context.getBean(IdentityRepository.class);
        var transactions = new org.springframework.transaction.support.TransactionTemplate(context.getBean(PlatformTransactionManager.class));
        transactions.executeWithoutResult(status -> {
            long originalVersion = identities.account(userId).authenticationVersion();
            jdbc.update("UPDATE iam_users SET authentication_version=authentication_version+1 WHERE id=?", userId);
            assertEquals(originalVersion + 1, identities.account(userId).authenticationVersion());
        });
    }

    /** 验证八小时会话边界、撤销归属和重复撤销的数据库权威保持原合同。 */
    @Test void sessionsKeepAbsoluteExpiryAndOwnerScopedRevocation() {
        bootstrap();
        var login = login("admin");
        var subject = sessions.subject(login.session().token());
        var identities = context.getBean(IdentityRepository.class);
        assertTrue(identities.sessionActive(subject, clock.instant().plusSeconds(28800).minusMillis(1)));
        assertFalse(identities.sessionActive(subject, clock.instant().plusSeconds(28800)));
        var revocations = context.getBean(io.lisops.controlplane.identity.service.SessionRevocationService.class);
        UUID sessionId = UUID.fromString(subject.sessionId());
        long entityId = jdbc.queryForObject("SELECT id FROM iam_sessions WHERE session_id=?", Long.class, sessionId);
        assertTrue(entityId > 9007199254740991L);
        assertNotEquals(sessionId.toString(), Long.toString(entityId));
        assertEquals("bigint", jdbc.queryForObject("SELECT pg_typeof(id)::text FROM iam_sessions WHERE session_id=?", String.class, sessionId));
        revocations.revoke(sessionId, nextId());
        assertTrue(identities.sessionActive(subject, clock.instant()));
        revocations.revoke(sessionId, subject.userId());
        assertFalse(identities.sessionActive(subject, clock.instant()));
        Instant revokedAt = jdbc.queryForObject("SELECT revoked_at FROM iam_sessions WHERE session_id=?", java.sql.Timestamp.class, sessionId).toInstant();
        clock.advance(Duration.ofSeconds(1));
        revocations.revoke(sessionId, subject.userId());
        assertEquals(revokedAt, jdbc.queryForObject("SELECT revoked_at FROM iam_sessions WHERE session_id=?", java.sql.Timestamp.class, sessionId).toInstant());
    }

    /**
     * 注入一次性密码文件删除失败，验证管理员、角色关系与审计一并回滚。
     *
     * @throws Exception 隔离数据库、Redis、受限文件或认证用例准备与执行失败
     */
    @Test void bootstrapFileDeletionFailureRollsBackAdministratorAndAudit() throws Exception {
        Path file = java.nio.file.Files.createTempFile("bootstrap-", ".fixture");
        try {
            restrictFixture(file);
            java.nio.file.Files.writeString(file, PASSWORD);
            context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("bootstrap-file", java.util.Map.of(
                    "lisops.security.bootstrap-password-file", file.toString(), "lisops.security.bootstrap-username", "admin")));
            assertTrue(java.nio.file.Files.isRegularFile(file, java.nio.file.LinkOption.NOFOLLOW_LINKS));
            try (var files = mockStatic(java.nio.file.Files.class, invocation -> {
                if (invocation.getMethod().getName().equals("delete") && file.equals(invocation.getArgument(0))) {
                    throw new java.io.IOException("INJECTED_DELETE_FAILURE");
                }
                return invocation.callRealMethod();
            })) {
                assertThrows(java.io.IOException.class, () -> context.getBean(org.springframework.boot.ApplicationRunner.class).run(null));
                assertEquals(0L, jdbc.queryForObject("SELECT count(*) FROM iam_users", Long.class));
                assertEquals(0L, jdbc.queryForObject("SELECT count(*) FROM iam_user_roles", Long.class));
                assertEquals(0L, jdbc.queryForObject("SELECT count(*) FROM audit_events", Long.class));
            }
            assertTrue(java.nio.file.Files.exists(file));
        } finally {
            java.nio.file.Files.deleteIfExists(file);
        }
    }

    /**
     * 将密码测试文件权限收紧到所有者，满足实际初始化边界。
     *
     * @param file 保存一次性管理员密码或测试夹具的受限普通文件路径
     * @throws Exception 隔离数据库、Redis、受限文件或认证用例准备与执行失败
     */
    private static void restrictFixture(Path file) throws Exception {
        if (java.nio.file.Files.getFileStore(file).supportsFileAttributeView("posix")) {
            java.nio.file.Files.setPosixFilePermissions(file, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
        } else {
            var acl = java.nio.file.Files.getFileAttributeView(file, java.nio.file.attribute.AclFileAttributeView.class);
            acl.setAcl(List.of(java.nio.file.attribute.AclEntry.newBuilder().setType(java.nio.file.attribute.AclEntryType.ALLOW)
                    .setPrincipal(acl.getOwner()).setPermissions(java.nio.file.attribute.AclEntryPermission.values()).build()));
        }
    }

    /** 验证五次失败触发的数据库锁独立于限流窗口，并在十五分钟边界解锁。 */
    @Test void databaseFiveFailureLockSurvivesTheRateWindowAndUnlocksAtExactlyFifteenMinutes() {
        bootstrap();
        var authentication = context.getBean(AuthenticationService.class);
        for (int failure = 0; failure < 5; failure++) {
            assertThrows(LoginRejected.class, () -> authentication.login(request("admin", "SYNTHETIC-wrong-password", "source")));
        }
        assertEquals(5, jdbc.queryForObject("SELECT login_failures FROM iam_users", Integer.class));
        assertEquals(clock.instant().plusSeconds(900), jdbc.queryForObject("SELECT locked_until FROM iam_users", java.sql.Timestamp.class).toInstant());
        clearLoginWindow("admin", "source");
        clock.advance(Duration.ofSeconds(899).plusMillis(999));
        assertThrows(LoginRejected.class, () -> authentication.login(request("admin", PASSWORD, "source")));
        clock.advance(Duration.ofMillis(1));
        assertNotNull(authentication.login(request("admin", PASSWORD, "source")).session());
        assertEquals(0, jdbc.queryForObject("SELECT login_failures FROM iam_users", Integer.class));
        assertNull(jdbc.queryForObject("SELECT locked_until FROM iam_users", java.sql.Timestamp.class));
    }

    /** 验证独立权威读取者及时看到撤权，账户重新启用不会复活旧 Cookie。 */
    @Test void independentAuthorityReadersSeeRoleRemovalDisableAndReenableWithoutRevivingOldCookies() {
        bootstrap();
        var administrator = login("admin");
        attach(administrator.session().token());
        var management = context.getBean(IdentityManagementService.class);
        var user = management.createUser(new IdentityDtos.CreateUser("reader", PASSWORD, Set.of(viewerRole)));
        var reader = login("reader");
        attach(reader.session().token());
        var first = context.getBean(SecurityAccess.class);
        var second = new SecurityAccessImpl(sessions, new IdentityRepository(context.getBean(IdentityUserMapper.class), context.getBean(IdentitySessionMapper.class), context.getBean(SnowflakeIds.class)), recovery, context.getBean(AccessAudit.class), clock);
        assertDoesNotThrow(() -> first.requireAction("host:read"));
        assertDoesNotThrow(() -> second.requireAction("host:read"));
        attach(administrator.session().token());
        management.updateUser(user.id(), new IdentityDtos.UpdateUser(true, Set.of()));
        attach(reader.session().token());
        assertEquals(403, assertThrows(ApiException.class, () -> first.requireAction("host:read")).status().value());
        assertEquals(403, assertThrows(ApiException.class, () -> second.requireAction("host:read")).status().value());
        attach(administrator.session().token());
        management.updateUser(user.id(), new IdentityDtos.UpdateUser(false, Set.of(operatorRole)));
        attach(reader.session().token());
        assertEquals(401, assertThrows(ApiException.class, second::current).status().value());
        attach(administrator.session().token());
        management.updateUser(user.id(), new IdentityDtos.UpdateUser(true, Set.of(operatorRole)));
        attach(reader.session().token());
        assertEquals(401, assertThrows(ApiException.class, first::current).status().value());
        attach(login("reader").session().token());
        assertDoesNotThrow(() -> second.requireAction("host:write"));
    }

    /** 验证禁用或删除最后管理员返回冲突，账户与认证版本均回滚。 */
    @Test void disablingOrDeletingTheFinalEffectiveAdministratorRollsBackWithConflict() {
        bootstrap();
        var administrator = login("admin");
        attach(administrator.session().token());
        EntityId userId = administrator.principal().userId();
        var management = context.getBean(IdentityManagementService.class);
        assertEquals(409, assertThrows(ApiException.class, () -> management.updateUser(userId,
                new IdentityDtos.UpdateUser(false, Set.of(adminRole)))).status().value());
        assertEquals(409, assertThrows(ApiException.class, () -> management.deleteUser(userId)).status().value());
        assertTrue(jdbc.queryForObject("SELECT enabled FROM iam_users WHERE id=?", Boolean.class, userId));
        assertNull(jdbc.queryForObject("SELECT deleted_at FROM iam_users WHERE id=?", java.sql.Timestamp.class, userId));
        assertEquals(0L, jdbc.queryForObject("SELECT authentication_version FROM iam_users WHERE id=?", Long.class, userId));
        assertDoesNotThrow(() -> context.getBean(SecurityAccess.class).requireAction("identity:manage"));
    }

    /** 验证未知账户、错误密码和禁用账户具有相同公开失败且不登记会话。 */
    @Test void unknownWrongAndDisabledCredentialsHaveIdenticalPublicFailureAndNoSession() {
        bootstrap();
        EntityId disabled = nextId();
        jdbc.update("INSERT INTO iam_users(id,username,password_hash,recovery_generation,enabled) VALUES (?,?,?,?,false)",
                disabled, "disabled", context.getBean(PasswordHasher.class).hash(PASSWORD), generation);
        var authentication = context.getBean(AuthenticationService.class);
        String message = null;
        for (var submitted : List.of(request("missing", PASSWORD, "unknown"), request("admin", "SYNTHETIC-wrong-password", "wrong"),
                request("disabled", PASSWORD, "disabled"))) {
            var rejection = assertThrows(LoginRejected.class, () -> authentication.login(submitted));
            assertEquals("AUTH_FAILED", rejection.code());
            if (message == null) message = rejection.getMessage();
            else assertEquals(message, rejection.getMessage());
        }
        assertEquals(0L, jdbc.queryForObject("SELECT count(*) FROM iam_sessions", Long.class));
    }

    /**
     * 验证审计回滚且 Redis 清理失败时，残留令牌仍因缺少数据库权威而拒绝。
     *
     * @throws Exception 隔离数据库、Redis、受限文件或认证用例准备与执行失败
     */
    @Test void auditRollbackAndFailedRedisCleanupCannotMakeAnUncommittedSessionAuthoritative() throws Exception {
        bootstrap();
        try (var connection = migrationConnection(); var statement = connection.createStatement()) {
            statement.execute("ALTER TABLE " + schema + ".audit_events ADD CONSTRAINT injected_login_audit_failure CHECK(action <> 'auth:login') NOT VALID");
        }
        doThrow(new ApiException("AUTH_UNAVAILABLE", "身份服务暂时不可用", HttpStatus.SERVICE_UNAVAILABLE)).when(sessions).revoke(anyString());
        assertThrows(DataAccessException.class, () -> login("admin"));
        assertEquals(0L, jdbc.queryForObject("SELECT count(*) FROM iam_sessions", Long.class));
        assertEquals(1, issuedTokens.size());
        String uncommitted = issuedTokens.iterator().next();
        assertNotNull(sessions.subject(uncommitted));
        attach(uncommitted);
        assertEquals(401, assertThrows(ApiException.class, () -> context.getBean(SecurityAccess.class).current()).status().value());
    }

    /**
     * 装配真实事务、可推进时钟、恢复代际和 Redis 会话服务。
     *
     * @throws Exception 解析持久化映射或初始化真实事务和会话依赖失败
     */
    private void configureContext() throws Exception {
        context = new AnnotationConfigApplicationContext();
        context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("role", java.util.Map.of("lisops.role", "control-plane")));
        context.register(TransactionConfiguration.class);
        context.registerBean(JdbcTemplate.class, () -> jdbc);
        var sql = MybatisPersistenceTestSupport.sqlSession(jdbc.getDataSource(), IdentityUserMapper.class,
                IdentityRoleMapper.class, IdentitySessionMapper.class, AuditMapper.class);
        context.registerBean(IdentityUserMapper.class, () -> sql.getMapper(IdentityUserMapper.class));
        context.registerBean(IdentityRoleMapper.class, () -> sql.getMapper(IdentityRoleMapper.class));
        context.registerBean(IdentitySessionMapper.class, () -> sql.getMapper(IdentitySessionMapper.class));
        context.registerBean(AuditMapper.class, () -> sql.getMapper(AuditMapper.class));
        context.registerBean(SnowflakeIds.class, () -> {
            SnowflakeIds generator = mock(SnowflakeIds.class);
            when(generator.generate()).thenAnswer(invocation -> nextId().value());
            return generator;
        });
        context.registerBean(Clock.class, () -> clock);
        recovery = mock(TrustedRecovery.class);
        when(recovery.current()).thenReturn(new TrustedRecovery.Current(generation, 1));
        context.registerBean(TrustedRecovery.class, () -> recovery);
        redis = realRedis();
        context.registerBean(SecurityRedis.class, () -> redis);
        context.registerBean(BrowserSessions.class, this::trackedSessions);
        context.register(AuditRepository.class, AuditWriterImpl.class, PasswordHasher.class, IdentityRepository.class, LoginRateLimiter.class,
                LoginDependencies.class, AuthenticationServiceImpl.class, BootstrapAdminServiceImpl.class, BootstrapAdminRunner.class, AccessAudit.class,
                SecurityAccessImpl.class, IdentityManagementRepository.class, IdentityManagementServiceImpl.class,
                io.lisops.controlplane.identity.service.impl.SessionRevocationServiceImpl.class);
        context.refresh();
    }
    /**
     * 使用真实 Redis DAO 构造会话组件，并跟踪本测试签发令牌用于清理。
     *
     * @return 供测试使用的会话组件
     */
    private BrowserSessions trackedSessions() {
        SaTokenDao dao = new SaTokenRedisDao(redis, new ObjectMapper());
        SaManager.setSaTokenDao(dao);
        StpLogic logic = new StpLogic("lisops") {
        /**
         * 将测试登录逻辑固定到当前独立 Redis DAO，避免共享全局会话存储。
         *
         * @return 当前测试独立 Redis 命名空间中的真实会话 DAO
         */
        @Override public SaTokenDao getSaTokenDao() { return dao; } };
        logic.setConfig(new SaTokenConfig().setTimeout(28800).setActiveTimeout(1800).setIsShare(false)
                .setAutoRenew(false).setIsPrint(false).setIsLog(false));
        sessions = spy(new BrowserSessions(logic, new BrowserSecurityProperties(List.of("http://localhost:5173"), true,
                "x".repeat(32), Path.of("."), "key", "key-id"), context.getBeanProvider(Clock.class)));
        doAnswer(invocation -> {
            BrowserSessions.Issued issued = (BrowserSessions.Issued) invocation.callRealMethod();
            issuedTokens.add(issued.token());
            return issued;
        }).when(sessions).issue(any(), anyString(), anyLong());
        return sessions;
    }
    /**
     * 为本次唯一测试环境建立真实 Redis 连接和命名空间。
     *
     * @return 限定本次唯一测试环境命名空间的真实 Redis 访问组件
     */
    private SecurityRedis realRedis() {
        var settings = new DependencyProperties.Redis(required("LISOPS_TEST_REDIS_HOST"),
                Integer.parseInt(required("LISOPS_TEST_REDIS_PORT")), required("LISOPS_TEST_REDIS_PASSWORD"), Duration.ofMillis(500));
        return new SecurityRedis(new RuntimeProperties("control-plane", "test", redisEnvironment, null, null, null), testRedisTemplate(new DependencyProperties(null, settings, null, null, null, null)));
    }
    /** 通过实际初始化服务建立当前测试管理员。 */
    private void bootstrap() { assertTrue(context.getBean(BootstrapAdminService.class).initialize("admin", PASSWORD)); }
    /**
     * 按稳定角色编码读取新库生成的实体身份，夹具不依赖种子主键常量。
     * @param code 既有内置角色的稳定编码
     * @return 迁移后该角色的实际雪花实体身份
     */
    private EntityId roleId(String code) {
        return jdbc.queryForObject("SELECT id FROM iam_roles WHERE code=?", (rs, row) -> new EntityId(rs.getLong(1)), code);
    }

    /**
     * 使用固定合成密码和指定用户名执行真实认证服务。
     *
     * @param username 符合平台账户编码约束的用户名
     * @return 真实认证服务签发的会话及当前认证主体
     */
    private AuthenticationTypes.LoginResult login(String username) { return context.getBean(AuthenticationService.class).login(request(username, PASSWORD, username)); }
    /**
     * 构造指定用户名、密码与来源的登录服务请求。
     *
     * @param username 符合平台账户编码约束的用户名
     * @param password 待按密码策略校验或验证的密码明文，禁止记录日志
     * @param source 登录请求来源，用于独立的来源维度限流
     * @return 用例指定用户名、密码和来源的登录服务请求
     */
    private static AuthenticationTypes.LoginIdentity request(String username, String password, String source) { return new AuthenticationTypes.LoginIdentity(username, password, source); }
    /**
     * 将测试会话令牌放入 Cookie 并绑定到当前请求线程。
     *
     * @param token 测试请求携带的会话令牌；null 表示匿名请求
     */
    private static void attach(String token) {
        var request = new MockHttpServletRequest();
        request.setCookies(new Cookie("lisops_local_session", token));
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
    }
    /**
     * 只删除当前账户与来源的限流键，便于单独验证数据库锁定时限。
     *
     * @param username 符合平台账户编码约束的用户名
     * @param source 登录请求来源，用于独立的来源维度限流
     */
    private void clearLoginWindow(String username, String source) {
        redis.delete("login-limit:account:" + SecuritySecrets.sha256(username));
        redis.delete("login-limit:source:" + SecuritySecrets.sha256(source));
    }
    /**
     * 建立限定本测试 schema 的运行身份连接池。
     *
     * @return 限定本测试随机 schema 的运行身份连接池
     */
    private HikariDataSource runtimePool() {
        HikariConfig configuration = new HikariConfig();
        configuration.setJdbcUrl(required("LISOPS_TEST_DB_URL")); configuration.setUsername(runtimeUsername());
        configuration.setPassword(required("LISOPS_TEST_DB_PASSWORD")); configuration.setSchema(schema);
        configuration.setMaximumPoolSize(6); configuration.setMinimumIdle(0);
        return new HikariDataSource(configuration);
    }
    /**
     * 使用显式测试迁移身份建立数据库管理连接。
     *
     * @return 使用测试迁移身份的数据库连接，调用方负责关闭
     * @throws Exception 隔离数据库、Redis、受限文件或认证用例准备与执行失败
     */
    private static Connection migrationConnection() throws Exception {
        return DriverManager.getConnection(required("LISOPS_TEST_DB_URL"), required("LISOPS_TEST_DB_MIGRATION_USERNAME"), required("LISOPS_TEST_DB_MIGRATION_PASSWORD"));
    }
    /**
     * 验证运行用户名为受限标识符，防止测试授权 SQL 注入。
     *
     * @return 通过合法标识符校验的测试运行数据库用户名
     * @throws IllegalArgumentException 测试运行数据库用户名不符合 SQL 标识符约束
     */
    private static String runtimeUsername() {
        String username = required("LISOPS_TEST_DB_USERNAME");
        if (!username.matches("[a-z_][a-z0-9_]{0,62}")) throw new IllegalArgumentException("runtime test database username invalid");
        return username;
    }
    /**
     * 要求明确提供数据库或 Redis 测试配置。
     *
     * @param key 必须存在且非空白的环境变量名称
     * @return 指定必需测试环境变量的原始非空白值
     * @throws IllegalStateException 用例所需的环境变量未配置或为空白
     */
    private static String required(String key) {
        String configured = System.getenv(key);
        if (configured == null || configured.isBlank()) throw new IllegalStateException("Missing test configuration: " + key);
        return configured;
    }
    /** 为隔离数据库测试提供真实事务管理器。 */
    @Configuration(proxyBeanMethods = false) @EnableTransactionManagement
    static class TransactionConfiguration {
        /**
         * 为测试业务代理提供真实 JDBC 事务管理器。
         *
         * @param jdbc 参与当前业务事务的 JDBC 数据库访问入口
         * @return 基于测试数据源的真实 JDBC 事务管理器
         */
        @Bean PlatformTransactionManager transactionManager(JdbcTemplate jdbc) { return new DataSourceTransactionManager(jdbc.getDataSource()); }
    }
    /** 在多个时区视图间共享可推进时间，验证精确的账户锁定边界。 */
    private static final class AdjustableClock extends Clock {
        private final AtomicReference<Instant> instant;
        private final ZoneId zone;
        /**
         * 以初始时刻或共享时刻引用构造测试时钟视图。
         *
         * @param instant 测试时钟的初始时刻
         */
        AdjustableClock(Instant instant) { this(new AtomicReference<>(instant), ZoneOffset.UTC); }
        /**
         * 以初始时刻或共享时刻引用构造测试时钟视图。
         *
         * @param instant 多个时区视图共享的可推进时刻引用
         * @param zone 需要表示的时区视图，不改变共享测试时刻
         */
        private AdjustableClock(AtomicReference<Instant> instant, ZoneId zone) { this.instant = instant; this.zone = zone; }
        /**
         * 推进多个时区视图共同持有的测试时间。
         *
         * @param duration 测试时钟需要向前推进的时长
         */
        void advance(Duration duration) { instant.updateAndGet(previous -> previous.plus(duration)); }
        /**
         * 返回该测试时钟视图的时区。
         *
         * @return 当前测试时钟视图使用的时区
         */
        @Override public ZoneId getZone() { return zone; }
        /**
         * 创建共享同一可变时刻的新时区视图。
         *
         * @param zone 需要表示的时区视图，不改变共享测试时刻
         * @return 共享同一可变时刻、使用指定时区的新测试时钟视图
         */
        @Override public Clock withZone(ZoneId zone) { return new AdjustableClock(instant, zone); }
        /**
         * 读取测试当前共享时刻。
         *
         * @return 当前所有时区视图共享的测试时刻
         */
        @Override public Instant instant() { return instant.get(); }
    }
    private static final java.util.List<org.springframework.context.annotation.AnnotationConfigApplicationContext> testRedisContexts = new java.util.ArrayList<>();

    /**
     * 由官方自动配置创建真实 Redis 模板，登记上下文以统一释放其工厂和客户端资源。
     * @param dependencies 隔离 Redis 配置
     * @return 由本测试上下文管理连接生命周期的官方字符串模板
     */
    private static org.springframework.data.redis.core.StringRedisTemplate testRedisTemplate(DependencyProperties dependencies) {
        var settings = dependencies.redis();
        var redisContext = new org.springframework.context.annotation.AnnotationConfigApplicationContext();
        org.springframework.boot.test.util.TestPropertyValues.of(
                "spring.data.redis.host=" + settings.host(), "spring.data.redis.port=" + settings.port(),
                "spring.data.redis.password=" + settings.password(), "spring.data.redis.timeout=" + settings.timeout(),
                "spring.data.redis.connect-timeout=" + settings.timeout(),
                "spring.data.redis.lettuce.shutdown-timeout=100ms", "spring.data.redis.lettuce.pool.enabled=false")
                .applyTo(redisContext);
        redisContext.register(org.springframework.boot.autoconfigure.data.redis.RedisAutoConfiguration.class);
        testRedisContexts.add(redisContext);
        redisContext.refresh();
        return redisContext.getBean(org.springframework.data.redis.core.StringRedisTemplate.class);
    }

    /** 在撤销令牌、清理隔离命名空间后关闭本测试拥有的官方 Redis 上下文。 */
    private static void closeTestConnections() {
        testRedisContexts.forEach(org.springframework.context.annotation.AnnotationConfigApplicationContext::close);
        testRedisContexts.clear();
    }

}
