package io.lisops.controlplane.registration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.lisops.controlplane.audit.AuditWriter;
import io.lisops.controlplane.identity.SecurityAccess;
import io.lisops.foundation.http.ApiException;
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

class RegistrationCredentialIntegrationTest {
    private final String generation = SecuritySecrets.randomToken();
    private final UUID userId = UUID.randomUUID();
    private final UUID hostId = UUID.randomUUID();
    private final Instant now = Instant.now().minusSeconds(1).truncatedTo(java.time.temporal.ChronoUnit.MICROS);
    private String schema;
    private HikariDataSource runtime;
    private JdbcTemplate jdbc;
    private AnnotationConfigApplicationContext context;
    private SecurityAccess access;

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
        jdbc = new JdbcTemplate(runtime);
        seedAssets();
        configureTransactions();
    }

    @AfterEach void removeIsolatedSchema() throws Exception {
        if (context != null) context.close();
        if (runtime != null) runtime.close();
        if (schema == null) return;
        try (Connection migration = migrationConnection(); var statement = migration.createStatement()) {
            statement.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
        }
    }

    private void configureTransactions() {
        context = new AnnotationConfigApplicationContext();
        context.getEnvironment().getPropertySources().addFirst(new org.springframework.core.env.MapPropertySource(
                "isolated-role", java.util.Map.of("lisops.role", "control-plane")));
        context.register(TransactionConfiguration.class);
        context.registerBean(JdbcTemplate.class, () -> jdbc);
        context.registerBean(Clock.class, () -> Clock.fixed(now, ZoneOffset.UTC));
        var recovery = mock(TrustedRecovery.class);
        when(recovery.current()).thenReturn(new TrustedRecovery.Current(generation, 1));
        context.registerBean(TrustedRecovery.class, () -> recovery);
        access = mock(SecurityAccess.class);
        when(access.current()).thenReturn(new SecurityAccess.Principal(userId, "testuser", Set.of("credential:read", "credential:revoke"), generation));
        context.registerBean(SecurityAccess.class, () -> access);
        context.register(AuditWriter.class, RegistrationCredentialRepository.class, RegistrationCredentialConsumer.class,
                RegistrationCredentialService.class);
        context.refresh();
    }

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

    @Test void oldGenerationWrongHostTamperingAndExpiredInputsLeaveNoBinding() {
        String valid = issuedCredential(now.plusSeconds(600));
        var consumer = context.getBean(RegistrationCredentialConsumer.class);
        String old = valid.replace(generation, SecuritySecrets.randomToken());
        String tampered = valid.substring(0, valid.lastIndexOf('.') + 1) + SecuritySecrets.randomToken();
        for (String submitted : List.of(old, tampered)) {
            assertThatThrownBy(() -> consumer.consume(hostId, submitted)).isInstanceOf(ApiException.class);
        }
        assertThatThrownBy(() -> consumer.consume(UUID.randomUUID(), valid)).isInstanceOf(ApiException.class);
        String expired = issuedCredential(now.minusMillis(1));
        assertThatThrownBy(() -> consumer.consume(hostId, expired)).isInstanceOf(ApiException.class);
        assertThat(count("registration_bindings")).isZero();
        assertThat(count("audit_events")).isZero();
    }

    @Test void revokedCredentialsStayTerminalAndConcurrentRevokeIsAuditedOnce() throws Exception {
        String submitted = issuedCredential(now.plusSeconds(600));
        UUID id = RegistrationCredentialParser.parse(submitted).id();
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
        UUID nextId = RegistrationCredentialParser.parse(next).id();
        assertThat(jdbc.queryForObject("SELECT status FROM registration_credentials WHERE id=?", String.class, nextId)).isEqualTo("ISSUED");
        assertThat(count("registration_bindings")).isEqualTo(1);
    }

    private String issuedCredential(Instant expiry) {
        UUID id = UUID.randomUUID();
        String secret = SecuritySecrets.randomToken();
        jdbc.update("""
                INSERT INTO registration_credentials(id,host_id,secret_digest,recovery_generation,issued_by,issued_at,expires_at)
                VALUES (?,?,?,?,?,?,?)
                """, id, hostId, SecuritySecrets.sha256(secret), generation, userId,
                java.sql.Timestamp.from(expiry.minusSeconds(600)), java.sql.Timestamp.from(expiry));
        return "lisreg1." + generation + "." + id + "." + secret;
    }

    private void seedAssets() {
        jdbc.update("INSERT INTO iam_users(id,username,password_hash,recovery_generation) VALUES (?,'testuser',?,?)",
                userId, "$argon2id$v=19$SYNTHETIC_HASH_NOT_USED_FOR_LOGIN", generation);
        jdbc.update("INSERT INTO hosts(id,identifier,name,address,platform) VALUES (?,'test-host','测试主机','test.invalid','LINUX')", hostId);
        jdbc.update("INSERT INTO iam_user_roles(user_id,role_id) VALUES (?, '00000000-0000-0000-0000-000000000002')",userId);
        jdbc.update("INSERT INTO host_grants(id,host_id,user_id,recovery_generation,created_by) VALUES (?,?,?,?,?)",
                UUID.randomUUID(),hostId,userId,generation,userId);
    }

    private HikariDataSource runtimePool() {
        var configuration = new HikariConfig();
        configuration.setJdbcUrl(required("LISOPS_TEST_DB_URL"));
        configuration.setUsername(required("LISOPS_TEST_DB_USERNAME"));
        configuration.setPassword(required("LISOPS_TEST_DB_PASSWORD"));
        configuration.setSchema(schema);
        configuration.setMaximumPoolSize(12);
        return new HikariDataSource(configuration);
    }

    private long count(String table) {
        return jdbc.queryForObject("SELECT count(*) FROM " + table, Long.class);
    }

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
        @Bean PlatformTransactionManager transactions(JdbcTemplate jdbc) {
            return new DataSourceTransactionManager(jdbc.getDataSource());
        }
    }
}
