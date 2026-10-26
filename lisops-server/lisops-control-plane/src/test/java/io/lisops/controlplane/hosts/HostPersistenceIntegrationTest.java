package io.lisops.controlplane.hosts;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.lisops.controlplane.audit.AuditWriter;
import io.lisops.controlplane.identity.IdentityActions;
import io.lisops.controlplane.identity.SecurityAccess;
import io.lisops.foundation.http.ApiException;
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
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;

class HostPersistenceIntegrationTest {
    private final String generation = SecuritySecrets.randomToken();
    private final UUID userId = UUID.randomUUID();
    private final AtomicReference<Set<UUID>> visible = new AtomicReference<>(Set.of());
    private String schema;
    private HikariDataSource runtime;
    private JdbcTemplate jdbc;
    private AnnotationConfigApplicationContext context;
    private HostService hosts;
    private HostGroupService groups;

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
        jdbc = new JdbcTemplate(runtime);
        jdbc.update("INSERT INTO iam_users(id,username,password_hash,recovery_generation) VALUES (?,'hosttester',?,?)",
                userId, "$argon2id$v=19$SYNTHETIC_HASH_NOT_USED_FOR_LOGIN", generation);
        configureTransactions();
        hosts = context.getBean(HostService.class);
        groups = context.getBean(HostGroupService.class);
    }

    @AfterEach void removeIsolatedSchema() throws Exception {
        if (context != null) context.close();
        if (runtime != null) runtime.close();
        if (schema == null) return;
        try (Connection migration = migrationConnection(); var statement = migration.createStatement()) {
            statement.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
        }
    }

    @Test void addressTypesPersistAsUnregisteredAssetsWithExplicitCreatorGrantAndNoSecrets() throws Exception {
        var json = new ObjectMapper().findAndRegisterModules();
        List<String> addresses = List.of("192.0.2.10", "2001:db8::10", "host-10.example.test");
        for (int index = 0; index < addresses.size(); index++) {
            HostTypes.Host host = createHost("host-" + index, "Host " + index, addresses.get(index), null);
            assertThat(host.address()).isEqualTo(addresses.get(index));
            assertThat(host.registrationStatus()).isEqualTo(HostTypes.RegistrationStatus.UNREGISTERED);
            assertThat(host.description()).isEmpty();
            assertThat(host.version()).isZero();
            assertThat(jdbc.queryForObject("SELECT address FROM hosts WHERE id=?", String.class, host.id())).isEqualTo(host.address());
            assertThat(jdbc.queryForObject("SELECT count(*) FROM host_grants WHERE host_id=? AND user_id=? AND recovery_generation=?",
                    Long.class, host.id(), userId, generation)).isEqualTo(1);
            assertThat(json.writeValueAsString(host)).doesNotContain("password", "secret", "digest", "credential", "token", "authorization");
        }
        assertThat(count("hosts")).isEqualTo(3);
        assertThat(count("audit_events")).isEqualTo(6);
    }

    @Test void authorizedPaginationAndCombinedFiltersPreserveScopeAndRejectSortingInjection() {
        HostTypes.Group group = groups.create(new HostTypes.GroupCreate("应用主机"));
        List<HostTypes.Host> created = new ArrayList<>();
        for (int index = 1; index <= 7; index++) {
            created.add(createHost("asset-" + index, (index % 2 == 1 ? "alpha-" : "beta-") + index,
                    "asset-" + index + ".example.test", index <= 3 || index == 6 ? group.id() : null));
        }
        Set<UUID> allowed = Set.copyOf(created.subList(0, 5).stream().map(HostTypes.Host::id).toList());
        visible.set(allowed);
        List<UUID> selected = new ArrayList<>();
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

    private void configureTransactions() {
        context = new AnnotationConfigApplicationContext();
        context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("isolated-role", Map.of("lisops.role", "control-plane")));
        context.register(TransactionConfiguration.class);
        context.registerBean(JdbcTemplate.class, () -> jdbc);
        context.registerBean(Clock.class, Clock::systemUTC);
        SecurityAccess access = mock(SecurityAccess.class);
        when(access.current()).thenReturn(new SecurityAccess.Principal(userId, "hosttester", IdentityActions.ALL, generation));
        when(access.visibleHostIds()).thenAnswer(invocation -> visible.get());
        doAnswer(invocation -> { requireVisible(Set.of(invocation.getArgument(0, UUID.class))); return null; })
                .when(access).requireHost(any(UUID.class));
        doAnswer(invocation -> { requireVisible(invocation.getArgument(0)); return null; })
                .when(access).requireHosts(anyCollection());
        context.registerBean(SecurityAccess.class, () -> access);
        context.register(AuditWriter.class, HostRepository.class, HostGroupRepository.class, HostGrantRepository.class,
                HostService.class, HostGroupService.class);
        context.refresh();
    }

    private HostTypes.Host createHost(String identifier, String name, String address, UUID groupId) {
        HostTypes.Host created = hosts.create(new HostTypes.HostCreate(identifier, name, address, null, HostTypes.Platform.LINUX, groupId));
        visible.updateAndGet(previous -> { Set<UUID> granted = new HashSet<>(previous); granted.add(created.id()); return Set.copyOf(granted); });
        return created;
    }

    private void requireVisible(Collection<UUID> hostIds) {
        if (!visible.get().containsAll(hostIds)) throw new ApiException("FORBIDDEN", "权限不足", HttpStatus.FORBIDDEN);
    }

    private int updateStatus(CountDownLatch start, HostTypes.Host host, String name) throws InterruptedException {
        start.await();
        try { hosts.update(host.id(), update(host, name)); return 200; }
        catch (ApiException conflict) { return conflict.status().value(); }
    }

    private static HostTypes.HostUpdate update(HostTypes.Host host, String name) {
        return new HostTypes.HostUpdate(host.identifier(), name, host.address(), host.description(), host.platform(), host.groupId(), host.version());
    }

    private static HostTypes.HostFilter filter(long page, int size) { return new HostTypes.HostFilter(page, size, "name", "asc", null, null, null); }

    private static void assertStatus(Runnable operation, HttpStatus status) {
        assertThatThrownBy(operation::run).isInstanceOfSatisfying(ApiException.class,
                failure -> assertThat(failure.status()).isEqualTo(status));
    }

    private HikariDataSource runtimePool() {
        var configuration = new HikariConfig();
        configuration.setJdbcUrl(required("LISOPS_TEST_DB_URL"));
        configuration.setUsername(required("LISOPS_TEST_DB_USERNAME"));
        configuration.setPassword(required("LISOPS_TEST_DB_PASSWORD"));
        configuration.setSchema(schema);
        configuration.setMaximumPoolSize(6);
        return new HikariDataSource(configuration);
    }

    private long count(String table) { return jdbc.queryForObject("SELECT count(*) FROM " + table, Long.class); }

    private Connection migrationConnection() throws Exception {
        return DriverManager.getConnection(required("LISOPS_TEST_DB_URL"), required("LISOPS_TEST_DB_MIGRATION_USERNAME"),
                required("LISOPS_TEST_DB_MIGRATION_PASSWORD"));
    }

    private String runtimeUsername() {
        String username = required("LISOPS_TEST_DB_USERNAME");
        if (!username.matches("[a-z][a-z0-9_]{0,62}")) throw new IllegalArgumentException("Test role must be an identifier");
        return username;
    }

    private static String required(String variable) {
        String configured = System.getenv(variable);
        if (configured == null || configured.isBlank()) throw new IllegalStateException("Missing test environment: " + variable);
        return configured;
    }

    @Configuration(proxyBeanMethods = false)
    @EnableTransactionManagement
    static class TransactionConfiguration {
        @Bean PlatformTransactionManager transactions(JdbcTemplate jdbc) { return new DataSourceTransactionManager(jdbc.getDataSource()); }
    }
}
