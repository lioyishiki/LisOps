package io.lisops.controlplane.hosts;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.spring.MybatisSqlSessionFactoryBean;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.lisops.contracts.EntityId;
import io.lisops.controlplane.audit.repository.AuditRepository;
import io.lisops.controlplane.audit.service.AuditWriter;
import io.lisops.controlplane.audit.service.HostOperationChangeWriter;
import io.lisops.controlplane.audit.service.impl.AuditWriterImpl;
import io.lisops.controlplane.audit.service.impl.HostOperationChangeWriterImpl;
import io.lisops.controlplane.configuration.ControlPlaneMybatisConfiguration;
import io.lisops.controlplane.hosts.dto.HostTypes;
import io.lisops.controlplane.hosts.repository.HostGrantRepository;
import io.lisops.controlplane.hosts.repository.HostGroupRepository;
import io.lisops.controlplane.hosts.repository.HostRepository;
import io.lisops.controlplane.hosts.service.HostGrantService;
import io.lisops.controlplane.hosts.service.HostGroupService;
import io.lisops.controlplane.hosts.service.HostService;
import io.lisops.controlplane.hosts.service.impl.HostGrantServiceImpl;
import io.lisops.controlplane.hosts.service.impl.HostGroupServiceImpl;
import io.lisops.controlplane.hosts.service.impl.HostServiceImpl;
import io.lisops.controlplane.identity.dto.IdentityDtos;
import io.lisops.controlplane.identity.repository.IdentityManagementRepository;
import io.lisops.controlplane.identity.service.IdentityManagementService;
import io.lisops.controlplane.identity.service.SecurityAccess;
import io.lisops.controlplane.identity.service.impl.IdentityManagementServiceImpl;
import io.lisops.controlplane.identity.validation.IdentityActions;
import io.lisops.controlplane.identity.validation.PasswordHasher;
import io.lisops.foundation.http.ApiException;
import io.lisops.foundation.persistence.PersistenceConfiguration;
import io.lisops.foundation.persistence.id.SnowflakeIds;
import io.lisops.foundation.security.SecuritySecrets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.ibatis.session.SqlSessionFactory;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionTemplate;
import static io.lisops.controlplane.support.TestEntityIds.nextId;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 用隔离数据库验证主机授权范围、乐观锁和资产审计原子性。 */
class HostPersistenceIntegrationTest {
    private final String generation = SecuritySecrets.randomToken();
    private final EntityId userId = nextId();
    private final AtomicReference<Set<EntityId>> visible = new AtomicReference<>(Set.of());
    private String schema;
    private HikariDataSource runtime;
    private JdbcTemplate jdbc;
    private AnnotationConfigApplicationContext context;
    private HostService hosts;
    private HostGroupService groups;

    /**
     * 建立随机隔离 schema、迁移结构并配置真实事务与测试身份。
     *
     * @throws Exception 隔离数据库的准备、清理或并发测试任务执行失败
     */
    @BeforeEach void createIsolatedSchema() throws Exception {
        schema = "p03_hosts_" + UUID.randomUUID().toString().replace("-", "");
        try (Connection migration = migrationConnection(); var statement = migration.createStatement()) {
            statement.execute("CREATE SCHEMA " + schema);
            statement.execute("GRANT USAGE ON SCHEMA " + schema + " TO " + runtimeUsername());
            statement.execute("ALTER DEFAULT PRIVILEGES IN SCHEMA " + schema
                    + " GRANT SELECT, INSERT, UPDATE, DELETE ON TABLES TO " + runtimeUsername());
        }
        Flyway.configure().dataSource(required("LISOPS_TEST_DB_URL"), required("LISOPS_TEST_DB_MIGRATION_USERNAME"),
                required("LISOPS_TEST_DB_MIGRATION_PASSWORD")).schemas(schema).defaultSchema(schema).load().migrate();
        runtime = runtimePool();
        jdbc = io.lisops.controlplane.support.MybatisPersistenceTestSupport.jdbc(runtime);
        jdbc.update("INSERT INTO iam_users(id,username,password_hash,recovery_generation) VALUES (?,'hosttester',?,?)",
                userId, "$argon2id$v=19$SYNTHETIC_HASH_NOT_USED_FOR_LOGIN", generation);
        configureTransactions();
        hosts = context.getBean(HostService.class);
        groups = context.getBean(HostGroupService.class);
    }

    /**
     * 关闭上下文和运行连接池，再仅移除本测试 schema。
     *
     * @throws Exception 隔离数据库的准备、清理或并发测试任务执行失败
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
     * 验证各类地址资产保存为未注册状态，创建者获显式授权且公开视图无秘密。
     *
     * @throws Exception 隔离数据库的准备、清理或并发测试任务执行失败
     */
    @Test void addressTypesPersistAsUnregisteredAssetsWithExplicitCreatorGrantAndNoSecrets() throws Exception {
        var json = new ObjectMapper().findAndRegisterModules().registerModule(new io.lisops.foundation.http.EntityIdJsonModule());
        List<String> addresses = List.of("192.0.2.10", "2001:db8::10", "host-10.example.test");
        for (int index = 0; index < addresses.size(); index++) {
            HostTypes.Host host = createHost("host-" + index, "Host " + index, addresses.get(index), null);
            assertThat(host.address()).isEqualTo(addresses.get(index));
            assertThat(json.readTree(json.writeValueAsString(host)).path("id").isTextual()).isTrue();
            assertThat(json.readTree(json.writeValueAsString(host)).path("id").textValue()).isEqualTo(host.id().toString());
            assertThat(host.registrationStatus()).isEqualTo(HostTypes.RegistrationStatus.UNREGISTERED);
            assertThat(host.description()).isEmpty();
            assertThat(host.version()).isZero();
            assertThat(jdbc.queryForObject("SELECT address FROM hosts WHERE id=?", String.class, host.id())).isEqualTo(host.address());
            assertThat(jdbc.queryForObject("SELECT id FROM hosts WHERE id=?", Long.class, host.id())).isEqualTo(host.id().value());
            assertThat(jdbc.queryForObject("SELECT pg_typeof(id)::text FROM hosts WHERE id=?", String.class, host.id())).isEqualTo("bigint");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM host_grants WHERE host_id=? AND user_id=? AND recovery_generation=?",
                    Long.class, host.id(), userId, generation)).isEqualTo(1);
            assertThat(json.writeValueAsString(host)).doesNotContain("password", "secret", "digest", "credential", "token", "authorization");
        }
        assertThat(count("hosts")).isEqualTo(3);
        assertThat(count("audit_events")).isEqualTo(6);
    }

    /** 验证分页、组合过滤和分组统计均遵守资源范围并拒绝排序注入。 */
    @Test void authorizedPaginationAndCombinedFiltersPreserveScopeAndRejectSortingInjection() {
        HostTypes.Group group = groups.create(new HostTypes.GroupCreate("应用主机"));
        List<HostTypes.Host> created = new ArrayList<>();
        for (int index = 1; index <= 7; index++) {
            created.add(createHost("asset-" + index, (index % 2 == 1 ? "alpha-" : "beta-") + index,
                    "asset-" + index + ".example.test", index <= 3 || index == 6 ? group.id() : null));
        }
        Set<EntityId> allowed = Set.copyOf(created.subList(0, 5).stream().map(HostTypes.Host::id).toList());
        visible.set(allowed);
        List<EntityId> selected = new ArrayList<>();
        for (int page = 1; page <= 3; page++) {
            HostTypes.Page<HostTypes.Host> selection = hosts.page(filter(page, 2));
            assertThat(selection.total()).isEqualTo(5);
            assertThat(selection.items()).hasSize(page == 3 ? 1 : 2);
            selected.addAll(selection.items().stream().map(HostTypes.Host::id).toList());
        }
        assertThat(selected).hasSize(5).doesNotHaveDuplicates().containsExactlyInAnyOrderElementsOf(allowed);
        var combined = new HostTypes.HostFilter(1, 20, "createdAt", "desc", group.id(), "alpha", HostTypes.RegistrationStatus.UNREGISTERED);
        assertThat(hosts.page(combined).items()).extracting(HostTypes.Host::identifier).containsExactlyInAnyOrder("asset-1", "asset-3");
        assertThat(hosts.page(new HostTypes.HostFilter(1, 20, "name", "asc", group.id(), "alpha", HostTypes.RegistrationStatus.REGISTERED)).total()).isZero();
        assertThat(groups.find(group.id()).memberCount()).isEqualTo(3);
        assertThat(groups.members(group.id(), filter(1, 20)).items()).extracting(HostTypes.Host::identifier)
                .containsExactlyInAnyOrder("asset-1", "asset-2", "asset-3");
        assertStatus(() -> hosts.page(new HostTypes.HostFilter(1, 20, "name; DROP TABLE hosts", "asc", null, null, null)), HttpStatus.BAD_REQUEST);
        assertThat(count("hosts")).isEqualTo(7);
    }

    /**
     * 验证相同版本的并发更新恰有一个成功，版本和成功审计各推进一次。
     *
     * @throws Exception 隔离数据库的准备、清理或并发测试任务执行失败
     */
    @Test void concurrentUpdatesWithTheSameVersionHaveExactlyOneWinner() throws Exception {
        HostTypes.Host host = createHost("concurrent", "Original", "concurrent.example.test", null);
        var start = new CountDownLatch(1);
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = threads.submit(() -> updateStatus(start, host, "First writer"));
            var second = threads.submit(() -> updateStatus(start, host, "Second writer"));
            start.countDown();
            assertThat(List.of(first.get(15, TimeUnit.SECONDS), second.get(15, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(200, 409);
        }
        HostTypes.Host persisted = hosts.find(host.id());
        assertThat(persisted.version()).isEqualTo(1);
        assertThat(persisted.name()).isIn("First writer", "Second writer");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_events WHERE action='host:update'", Long.class)).isEqualTo(1);
    }

    /** 验证非空分组不可删除，逻辑删除主机后成员关系解除。 */
    @Test void nonemptyGroupsRejectDeletionAndLogicalHostDeletionReleasesMembership() {
        HostTypes.Group group = groups.create(new HostTypes.GroupCreate("删除边界"));
        HostTypes.Host host = createHost("grouped", "Grouped", "grouped.example.test", group.id());
        assertStatus(() -> groups.delete(group.id(), group.version()), HttpStatus.CONFLICT);
        assertThat(hosts.find(host.id()).groupId()).isEqualTo(group.id());
        hosts.delete(host.id(), host.version());
        assertStatus(() -> hosts.find(host.id()), HttpStatus.NOT_FOUND);
        assertThat(hosts.page(filter(1, 20)).total()).isZero();
        assertThat(jdbc.queryForObject("SELECT deleted_at IS NOT NULL AND group_id IS NULL FROM hosts WHERE id=?",
                Boolean.class, host.id())).isTrue();
        groups.delete(group.id(), group.version());
        assertStatus(() -> groups.find(group.id()), HttpStatus.NOT_FOUND);
    }

    /** 验证混合授权批次整体回滚，不改变版本、分组或审计数量。 */
    @Test void mixedAuthorizationBatchCannotChangeAnyMemberOrWriteSuccessAudit() {
        HostTypes.Host allowed = createHost("allowed", "Allowed", "allowed.example.test", null);
        HostTypes.Host forbidden = createHost("forbidden", "Forbidden", "forbidden.example.test", null);
        HostTypes.Group target = groups.create(new HostTypes.GroupCreate("批量目标"));
        visible.set(Set.of(allowed.id()));
        long auditBefore = count("audit_events");
        var batch = new HostTypes.BatchGroup(List.of(new HostTypes.HostVersion(allowed.id(), 0L),
                new HostTypes.HostVersion(forbidden.id(), 0L)), target.id());
        assertStatus(() -> hosts.assignGroup(batch), HttpStatus.FORBIDDEN);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM hosts WHERE group_id IS NULL AND version=0", Long.class)).isEqualTo(2);
        assertThat(count("audit_events")).isEqualTo(auditBefore);
        assertThat(groups.find(target.id()).memberCount()).isZero();
    }

    /** 验证 XML 的空授权分支不泄露资产或成员数，删除仍检查不可见的有效成员。 */
    @Test void emptyVisibilityMatchesNoHostsAndCountsNoVisibleMembers() {
        HostTypes.Group group = groups.create(new HostTypes.GroupCreate("空授权边界"));
        createHost("invisible", "Hidden", "hidden.example.test", group.id());
        visible.set(Set.of());
        assertThat(hosts.page(filter(1, 20)).items()).isEmpty();
        assertThat(hosts.page(filter(1, 20)).total()).isZero();
        assertThat(groups.find(group.id()).memberCount()).isZero();
        assertThat(groups.list()).filteredOn(candidate -> candidate.id().equals(group.id()))
                .singleElement().extracting(HostTypes.Group::memberCount).isEqualTo(0L);
        assertStatus(() -> groups.delete(group.id(), group.version()), HttpStatus.CONFLICT);
    }

    /** 验证真实分组版本更新、空分组绑定和数据库默认值在 Mapper 切换后保持一致。 */
    @Test void groupVersionChecksAndNullAssignmentPreserveExistingContracts() {
        HostTypes.Group group = groups.create(new HostTypes.GroupCreate("  初始名称  "));
        assertThat(group.name()).isEqualTo("初始名称");
        assertThat(group.version()).isZero();
        assertThat(group.createdAt()).isNotNull();
        HostTypes.Group renamed = groups.update(group.id(), new HostTypes.GroupUpdate("  新名称  ", group.version()));
        assertThat(renamed.name()).isEqualTo("新名称");
        assertThat(renamed.version()).isEqualTo(1L);
        assertStatus(() -> groups.update(group.id(), new HostTypes.GroupUpdate("过期", group.version())), HttpStatus.CONFLICT);
        HostTypes.Host host = createHost("unbind", "Ungroup", "unbind.example.test", group.id());
        hosts.assignGroup(new HostTypes.BatchGroup(List.of(new HostTypes.HostVersion(host.id(), host.version())), null));
        assertThat(hosts.find(host.id()).groupId()).isNull();
        assertThat(hosts.find(host.id()).version()).isEqualTo(1L);
        groups.delete(group.id(), renamed.version());
        assertStatus(() -> groups.find(group.id()), HttpStatus.NOT_FOUND);
    }

    /** 验证用户与角色授权的代际、目标校验、排序读回及权限版本推进。 */
    @Test void grantMappersPreserveGenerationTargetValidationAndPermissionVersions() {
        HostTypes.Host host = createHost("grant-mapping", "Grant", "grant.example.test", null);
        HostGrantService grants = context.getBean(HostGrantService.class);
        HostGrantRepository repository = context.getBean(HostGrantRepository.class);
        EntityId targetId = nextId();
        EntityId roleId = jdbc.queryForObject("SELECT id FROM iam_roles WHERE code='VIEWER'", (rs, row) -> new EntityId(rs.getLong(1)));
        jdbc.update("INSERT INTO iam_users(id,username,password_hash,recovery_generation) VALUES (?,'granttarget',?,?)",
                targetId, "$argon2id$v=19$SYNTHETIC_HASH_NOT_USED_FOR_LOGIN", generation);
        jdbc.update("INSERT INTO iam_user_roles(user_id,role_id) VALUES (?,?)", targetId, roleId);
        assertStatus(() -> grants.create(host.id(), new HostTypes.GrantCreate(null, null)), HttpStatus.BAD_REQUEST);
        assertStatus(() -> grants.create(host.id(), new HostTypes.GrantCreate(targetId, roleId)), HttpStatus.BAD_REQUEST);
        assertStatus(() -> grants.create(host.id(), new HostTypes.GrantCreate(nextId(), null)), HttpStatus.NOT_FOUND);
        assertStatus(() -> grants.create(host.id(), new HostTypes.GrantCreate(null, nextId())), HttpStatus.NOT_FOUND);
        jdbc.update("UPDATE iam_users SET enabled=FALSE WHERE id=?", targetId);
        assertStatus(() -> grants.create(host.id(), new HostTypes.GrantCreate(targetId, null)), HttpStatus.NOT_FOUND);
        jdbc.update("UPDATE iam_users SET enabled=TRUE WHERE id=?", targetId);
        HostTypes.Grant direct = grants.create(host.id(), new HostTypes.GrantCreate(targetId, null));
        HostTypes.Grant role = grants.create(host.id(), new HostTypes.GrantCreate(null, roleId));
        assertThat(direct.userId()).isEqualTo(targetId);
        assertThat(direct.roleId()).isNull();
        assertThat(role.userId()).isNull();
        assertThat(role.roleId()).isEqualTo(roleId);
        assertThat(grants.list(host.id())).extracting(HostTypes.Grant::id).contains(direct.id(), role.id());
        assertThat(repository.list(host.id(), SecuritySecrets.randomToken())).isEmpty();
        assertStatus(() -> repository.delete(direct.id(), SecuritySecrets.randomToken()), HttpStatus.NOT_FOUND);
        assertThat(jdbc.queryForObject("SELECT permission_version FROM iam_users WHERE id=?", Long.class, targetId)).isEqualTo(2L);
        grants.delete(host.id(), direct.id());
        grants.delete(host.id(), role.id());
        assertThat(jdbc.queryForObject("SELECT permission_version FROM iam_users WHERE id=?", Long.class, targetId)).isEqualTo(4L);
        assertThat(grants.list(host.id())).extracting(HostTypes.Grant::id).doesNotContain(direct.id(), role.id());
    }

    /** 验证角色删除显式清理动作，仍被账户或主机授权引用时拒绝且保留动作。 */
    @Test void roleDeletionCleansActionsAndRejectsLiveReferencesWithoutPhysicalForeignKeys() {
        var identities = context.getBean(IdentityManagementService.class);
        var role = identities.createRole(new IdentityDtos.CreateRole("TEMPORARY", "临时角色", Set.of("host:read")));
        var host = createHost("role-reference", "Role", "role.example.test", null);
        var grants = context.getBean(HostGrantService.class);
        var grant = grants.create(host.id(), new HostTypes.GrantCreate(null, role.id()));
        assertStatus(() -> identities.deleteRole(role.id()), HttpStatus.CONFLICT);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM iam_role_actions WHERE role_id=?", Long.class, role.id())).isEqualTo(1);
        grants.delete(host.id(), grant.id());
        jdbc.update("INSERT INTO iam_user_roles(user_id,role_id) VALUES (?,?)", userId, role.id());
        assertStatus(() -> identities.deleteRole(role.id()), HttpStatus.CONFLICT);
        jdbc.update("DELETE FROM iam_user_roles WHERE user_id=? AND role_id=?", userId, role.id());
        identities.deleteRole(role.id());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM iam_roles WHERE id=?", Long.class, role.id())).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM iam_role_actions WHERE role_id=?", Long.class, role.id())).isZero();
    }

    /**
     * 验证先写入的授权提交后，等待中的角色删除重新检查引用并拒绝。
     * @throws Exception 并发业务调用、事务协调或超时断言失败
     */
    @Test void roleDeletionWaitsForPendingGrantAndRejectsTheCommittedReference() throws Exception {
        var identities = context.getBean(IdentityManagementService.class);
        var role = identities.createRole(new IdentityDtos.CreateRole("PENDING_GRANT", "并发授权", Set.of("host:read")));
        var host = createHost("pending-grant", "Pending", "pending.example.test", null);
        var written = new CountDownLatch(1);
        var commit = new CountDownLatch(1);
        var transactions = new TransactionTemplate(context.getBean(PlatformTransactionManager.class));
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var granting = threads.submit(() -> transactions.executeWithoutResult(status -> {
                context.getBean(HostGrantService.class).create(host.id(), new HostTypes.GrantCreate(null, role.id()));
                written.countDown();
                awaitCommit(commit);
            }));
            try {
                assertThat(written.await(10, TimeUnit.SECONDS)).isTrue();
                var deleting = threads.submit(() -> mutationStatus(() -> identities.deleteRole(role.id())));
                assertThatThrownBy(() -> deleting.get(250, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
                commit.countDown();
                granting.get(10, TimeUnit.SECONDS);
                assertThat(deleting.get(10, TimeUnit.SECONDS)).isEqualTo(409);
            } finally { commit.countDown(); }
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM host_grants WHERE role_id=?", Long.class, role.id())).isEqualTo(1);
    }

    /**
     * 验证先删除的角色提交后，等待中的授权拒绝缺失父行，不产生悬空引用。
     * @throws Exception 并发业务调用、事务协调或超时断言失败
     */
    @Test void pendingRoleDeletionPreventsANewGrantFromReferencingTheDeletedParent() throws Exception {
        var identities = context.getBean(IdentityManagementService.class);
        var role = identities.createRole(new IdentityDtos.CreateRole("PENDING_DELETE", "并发删除", Set.of("host:read")));
        var host = createHost("pending-delete", "Pending", "delete.example.test", null);
        var deleted = new CountDownLatch(1);
        var commit = new CountDownLatch(1);
        var transactions = new TransactionTemplate(context.getBean(PlatformTransactionManager.class));
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var deleting = threads.submit(() -> transactions.executeWithoutResult(status -> {
                identities.deleteRole(role.id());
                deleted.countDown();
                awaitCommit(commit);
            }));
            try {
                assertThat(deleted.await(10, TimeUnit.SECONDS)).isTrue();
                var granting = threads.submit(() -> mutationStatus(() -> context.getBean(HostGrantService.class)
                        .create(host.id(), new HostTypes.GrantCreate(null, role.id()))));
                assertThatThrownBy(() -> granting.get(250, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
                commit.countDown();
                deleting.get(10, TimeUnit.SECONDS);
                assertThat(granting.get(10, TimeUnit.SECONDS)).isEqualTo(404);
            } finally { commit.countDown(); }
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM host_grants WHERE role_id=?", Long.class, role.id())).isZero();
    }

    /**
     * 注入审计失败，验证资产、创建者授权和权限版本全部回滚。
     *
     * @throws Exception 隔离数据库的准备、清理或并发测试任务执行失败
     */
    @Test void rejectedAuditInsertionRollsBackHostUpdateAndCreationIncludingTheGrant() throws Exception {
        HostTypes.Host host = createHost("rollback", "Before update", "rollback.example.test", null);
        long auditBefore = count("audit_events");
        Long permissionsBefore = jdbc.queryForObject("SELECT permission_version FROM iam_users WHERE id=?", Long.class, userId);
        try (Connection migration = migrationConnection(); var statement = migration.createStatement()) {
            statement.execute("ALTER TABLE " + schema + ".audit_events ADD CONSTRAINT reject_audit CHECK(false) NOT VALID");
        }
        assertThatThrownBy(() -> hosts.update(host.id(), update(host, "Must roll back"))).isInstanceOf(DataAccessException.class);
        assertThat(hosts.find(host.id()).name()).isEqualTo("Before update");
        assertThat(hosts.find(host.id()).version()).isZero();
        assertThatThrownBy(() -> createHost("rollback-create", "Must not exist", "create.example.test", null))
                .isInstanceOf(DataAccessException.class);
        assertThat(count("hosts")).isEqualTo(1);
        assertThat(count("host_grants")).isEqualTo(1);
        assertThat(count("audit_events")).isEqualTo(auditBefore);
        assertThat(jdbc.queryForObject("SELECT permission_version FROM iam_users WHERE id=?", Long.class, userId)).isEqualTo(permissionsBefore);
    }

    /** 装配真实数据库事务和动态可见主机集合，模拟明确资源授权。 */
    private void configureTransactions() {
        context = new AnnotationConfigApplicationContext();
        context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("isolated-role",
                Map.of("lisops.role", "control-plane", "lisops.database.enabled", "true")));
        context.register(TransactionConfiguration.class, ControlPlaneMybatisConfiguration.class);
        context.registerBean(JdbcTemplate.class, () -> jdbc);
        context.registerBean(SnowflakeIds.class, () -> {
            SnowflakeIds generator = mock(SnowflakeIds.class);
            when(generator.generate()).thenAnswer(invocation -> nextId().value());
            return generator;
        });
        context.registerBean(Clock.class, Clock::systemUTC);
        context.registerBean(ObjectMapper.class, () -> new ObjectMapper().findAndRegisterModules().registerModule(new io.lisops.foundation.http.EntityIdJsonModule()));
        SecurityAccess access = mock(SecurityAccess.class);
        when(access.current()).thenReturn(new IdentityDtos.Principal(userId, "hosttester", IdentityActions.ALL, generation));
        when(access.auditActor()).thenReturn(userId);
        when(access.visibleHostIds()).thenAnswer(invocation -> visible.get());
        doAnswer(invocation -> { requireVisible(Set.of(invocation.getArgument(0, EntityId.class))); return null; })
                .when(access).requireHost(any(EntityId.class));
        doAnswer(invocation -> { requireVisible(invocation.getArgument(0)); return null; })
                .when(access).requireHosts(anyCollection());
        context.registerBean(SecurityAccess.class, () -> access);
        context.register(AuditRepository.class,AuditWriterImpl.class, HostRepository.class, HostGroupRepository.class, HostGrantRepository.class,
                HostServiceImpl.class, HostGroupServiceImpl.class, HostGrantServiceImpl.class, HostOperationChangeWriterImpl.class,
                IdentityManagementRepository.class, IdentityManagementServiceImpl.class, PasswordHasher.class);
        context.refresh();
    }

    /**
     * 通过实际服务创建测试资产，并将新资产加入测试可见集合。
     *
     * @param identifier 主机资产唯一业务标识
     * @param name 主机资产显示名称
     * @param address 待验证或持久化的主机字面地址，不进行网络解析
     * @param groupId 可选分组标识；null 表示不属于任何分组
     * @return 未删除主机的公开资产资料、分组归属及当前版本
     */
    private HostTypes.Host createHost(String identifier, String name, String address, EntityId groupId) {
        HostTypes.Host created = hosts.create(new HostTypes.HostCreate(identifier, name, address, null, HostTypes.Platform.LINUX, groupId));
        visible.updateAndGet(previous -> { Set<EntityId> granted = new HashSet<>(previous); granted.add(created.id()); return Set.copyOf(granted); });
        return created;
    }

    /**
     * 要求测试调用目标全部属于当前模拟资源范围。
     *
     * @param hostIds 本次操作必须完整验证的主机标识集合
     * @throws ApiException 当前测试身份没有目标主机的显式授权
     */
    private void requireVisible(Collection<EntityId> hostIds) {
        if (!visible.get().containsAll(hostIds)) throw new ApiException("FORBIDDEN", "权限不足", HttpStatus.FORBIDDEN);
    }

    /**
     * 等待测试允许当前外层事务提交，中断或超时均回滚该事务。
     * @param commit 由主测试释放的提交信号
     */
    private static void awaitCommit(CountDownLatch commit) {
        try { assertThat(commit.await(10, TimeUnit.SECONDS)).isTrue(); }
        catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("并发事务等待被中断", interrupted);
        }
    }

    /**
     * 将真实服务的成功或业务拒绝转换为并发测试断言的状态。
     * @param mutation 当前线程执行的事务服务调用
     * @return 成功时为 200，否则为业务异常的 HTTP 状态
     */
    private static int mutationStatus(Runnable mutation) {
        try { mutation.run(); return 200; }
        catch (ApiException rejection) { return rejection.status().value(); }
    }

    /**
     * 等待并发起跑信号，执行更新并返回成功或冲突状态。
     *
     * @param start 协调并发测试请求同时起跑的闭锁
     * @param host 当前测试或业务读取到的带版本主机资料
     * @param name 主机资产显示名称
     * @return 更新成功时为 200；乐观锁等 API 拒绝时为该错误的 HTTP 状态码
     * @throws InterruptedException 等待并发用例的起跑信号时线程被中断
     */
    private int updateStatus(CountDownLatch start, HostTypes.Host host, String name) throws InterruptedException {
        start.await();
        try { hosts.update(host.id(), update(host, name)); return 200; }
        catch (ApiException conflict) { return conflict.status().value(); }
    }

    /**
     * 保留原主机版本和其他字段，构造名称变更请求。
     *
     * @param host 当前测试或业务读取到的带版本主机资料
     * @param name 主机资产显示名称
     * @return 保留原资产及版本、仅替换指定名称的更新请求
     */
    private static HostTypes.HostUpdate update(HostTypes.Host host, String name) {
        return new HostTypes.HostUpdate(host.identifier(), name, host.address(), host.description(), host.platform(), host.groupId(), host.version());
    }

    /**
     * 构造按名称稳定升序排列的主机分页请求。
     *
     * @param page 从 1 开始的请求页码
     * @param size 每页记录数，业务查询上限为 100
     * @return 已冻结的主机分页、排序与组合过滤条件
     */
    private static HostTypes.HostFilter filter(long page, int size) { return new HostTypes.HostFilter(page, size, "name", "asc", null, null, null); }

    /**
     * 断言业务调用抛出的 API 错误具有指定 HTTP 状态。
     *
     * @param operation 测试需要断言业务错误的待执行操作
     * @param status 该业务拒绝路径预期返回的 HTTP 状态
     */
    private static void assertStatus(Runnable operation, HttpStatus status) {
        assertThatThrownBy(operation::run).isInstanceOfSatisfying(ApiException.class,
                failure -> assertThat(failure.status()).isEqualTo(status));
    }

    /**
     * 建立仅访问本次随机 schema 的运行身份连接池。
     *
     * @return 限定本测试随机 schema 的运行身份连接池
     */
    private HikariDataSource runtimePool() {
        var configuration = new HikariConfig();
        configuration.setJdbcUrl(required("LISOPS_TEST_DB_URL"));
        configuration.setUsername(required("LISOPS_TEST_DB_USERNAME"));
        configuration.setPassword(required("LISOPS_TEST_DB_PASSWORD"));
        configuration.setSchema(schema);
        configuration.setMaximumPoolSize(6);
        return new HikariDataSource(configuration);
    }

    /**
     * 读取隔离测试表当前记录数，用于验证无部分提交。
     *
     * @param table 由测试代码指定且位于当前隔离 schema 中的表名
     * @return 当前隔离 schema 中指定测试表的记录数量
     */
    private long count(String table) { return jdbc.queryForObject("SELECT count(*) FROM " + table, Long.class); }

    /**
     * 用显式测试迁移身份建立 schema 管理连接。
     *
     * @return 使用测试迁移身份的数据库连接，调用方负责关闭
     * @throws Exception 隔离数据库的准备、清理或并发测试任务执行失败
     */
    private Connection migrationConnection() throws Exception {
        return DriverManager.getConnection(required("LISOPS_TEST_DB_URL"), required("LISOPS_TEST_DB_MIGRATION_USERNAME"),
                required("LISOPS_TEST_DB_MIGRATION_PASSWORD"));
    }

    /**
     * 校验运行用户名为合法标识符，再用于测试授权语句。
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
     * 读取必需测试环境配置，缺失时直接失败。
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
         * 为真实 Mapper 装配与 JDBC 审计共享的会话工厂，保持同一数据源事务。
         *
         * @param jdbc 当前隔离 schema 的 JDBC 访问入口
         * @return 装载生产 XML 和拦截器的 MyBatis-Plus 会话工厂
         * @throws Exception 会话工厂或映射资源初始化失败
         */
        @Bean SqlSessionFactory sqlSessionFactory(JdbcTemplate jdbc) throws Exception {
            var factory = new MybatisSqlSessionFactoryBean();
            factory.setDataSource(jdbc.getDataSource());
            var configuration = new MybatisConfiguration();
            configuration.setMapUnderscoreToCamelCase(true);
            new ControlPlaneMybatisConfiguration().uuidTypeHandler().customize(configuration);
            factory.setConfiguration(configuration);
            factory.setMapperLocations(new PathMatchingResourcePatternResolver().getResources("classpath*:/mapper/**/*.xml"));
            factory.setPlugins(new PersistenceConfiguration().mybatisPlusInterceptor());
            return factory.getObject();
        }

        /**
         * 将测试数据源包装为真实 JDBC 事务管理器。
         *
         * @param jdbc 参与当前业务事务的 JDBC 数据库访问入口
         * @return 基于测试数据源的真实 JDBC 事务管理器
         */
        @Bean PlatformTransactionManager transactions(JdbcTemplate jdbc) { return new DataSourceTransactionManager(jdbc.getDataSource()); }
    }
}
