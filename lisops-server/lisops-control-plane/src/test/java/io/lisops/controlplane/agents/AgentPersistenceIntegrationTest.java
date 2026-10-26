package io.lisops.controlplane.agents;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.lisops.controlplane.audit.AuditWriter;
import io.lisops.controlplane.identity.SecurityAccess;
import io.lisops.controlplane.registration.RegistrationCredentialConsumer;
import io.lisops.controlplane.registration.RegistrationCredentialRepository;
import io.lisops.foundation.http.ApiException;
import io.lisops.foundation.security.SecuritySecrets;
import io.lisops.foundation.security.TrustedRecovery;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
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
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;

class AgentPersistenceIntegrationTest {
    private final String generation=SecuritySecrets.randomToken();
    private final UUID user=UUID.randomUUID();
    private final UUID host=UUID.randomUUID();
    private final MutableClock clock=new MutableClock(Instant.now().minusSeconds(1).truncatedTo(java.time.temporal.ChronoUnit.MICROS));
    private String schema;
    private HikariDataSource pool;
    private JdbcTemplate jdbc;
    private AnnotationConfigApplicationContext context;
    private TrustedRecovery recovery;
    private AgentRouteVerifier routes;

    @BeforeEach void prepare() throws Exception {
        schema="p04_"+UUID.randomUUID().toString().replace("-","");
        try (var connection=migration();var sql=connection.createStatement()) {
            sql.execute("CREATE SCHEMA "+schema);
            sql.execute("GRANT USAGE ON SCHEMA "+schema+" TO "+runtimeRole());
            sql.execute("ALTER DEFAULT PRIVILEGES IN SCHEMA "+schema+" GRANT SELECT,INSERT,UPDATE,DELETE ON TABLES TO "+runtimeRole());
        }
        Flyway.configure().dataSource(required("LISOPS_TEST_DB_URL"),required("LISOPS_TEST_DB_MIGRATION_USERNAME"),required("LISOPS_TEST_DB_MIGRATION_PASSWORD"))
                .schemas(schema).defaultSchema(schema).load().migrate();
        var config=new HikariConfig(); config.setJdbcUrl(required("LISOPS_TEST_DB_URL"));config.setUsername(runtimeRole());
        config.setPassword(required("LISOPS_TEST_DB_PASSWORD"));config.setSchema(schema);config.setMaximumPoolSize(12);
        pool=new HikariDataSource(config);jdbc=new JdbcTemplate(pool);seed();configure();
    }

    private void configure() {
        context=new AnnotationConfigApplicationContext();
        context.getEnvironment().getPropertySources().addFirst(new org.springframework.core.env.MapPropertySource("isolated-role",java.util.Map.of("lisops.role","control-plane")));
        context.register(Transactions.class);
        context.registerBean(JdbcTemplate.class,()->jdbc);context.registerBean(Clock.class,()->clock);
        recovery=mock(TrustedRecovery.class);when(recovery.current()).thenReturn(new TrustedRecovery.Current(generation,1));
        var manifest=new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode().put("epochHighWaterH",0).put("businessOpen",true);
        when(recovery.snapshot()).thenReturn(new TrustedRecovery.Snapshot(new TrustedRecovery.Current(generation,1),manifest,"0".repeat(64)));
        context.registerBean(TrustedRecovery.class,()->recovery);
        var access=mock(SecurityAccess.class);when(access.current()).thenReturn(new SecurityAccess.Principal(user,"agenttester",Set.of("host:read","credential:issue","credential:revoke"),generation));
        when(access.visibleHostIds()).thenReturn(Set.of(host));context.registerBean(SecurityAccess.class,()->access);
        routes=mock(AgentRouteVerifier.class);when(routes.current(any())).thenReturn(true);context.registerBean(AgentRouteVerifier.class,()->routes);
        context.register(AuditWriter.class,RegistrationCredentialRepository.class,RegistrationCredentialConsumer.class,AgentRepository.class,
                AgentCredentialService.class,AgentEpochAllocator.class,AgentPresenceService.class,AgentManagementService.class);
        context.refresh();
    }

    @AfterEach void cleanup() throws Exception {
        if (context!=null) context.close(); if (pool!=null) pool.close();
        if (schema!=null) try (var connection=migration();var sql=connection.createStatement()) { sql.execute("DROP SCHEMA IF EXISTS "+schema+" CASCADE"); }
    }

    @Test void twentyRegistrationsConsumeOnceAndKeepOnlyDigests() throws Exception {
        String bootstrap=bootstrap();var service=context.getBean(AgentCredentialService.class);
        var start=new CountDownLatch(1);var success=new AtomicInteger();var rejected=new AtomicInteger();
        try (var threads=Executors.newVirtualThreadPerTaskExecutor()) {
            var calls=java.util.stream.IntStream.range(0,20).mapToObj(index->threads.submit(()->{
                start.await();try { service.register(registration(bootstrap));success.incrementAndGet(); }
                catch (ApiException failure) { rejected.incrementAndGet(); }return true;
            })).toList();start.countDown();for (var call:calls) call.get(20,TimeUnit.SECONDS);
        }
        assertThat(success.get()).isEqualTo(1);assertThat(rejected.get()).isEqualTo(19);
        assertThat(count("agents")).isEqualTo(1);assertThat(count("registration_bindings")).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT secret_digest FROM agents",String.class)).matches("[0-9a-f]{64}");
        assertThat(jdbc.queryForObject("SELECT capabilities::text FROM agents",String.class)).isEqualTo("{BASIC_INFO,HEARTBEAT}");
        assertThat(jdbc.queryForObject("SELECT declared_capabilities::text FROM agents",String.class)).contains("EXEC");
    }

    @Test void issuerRevocationOrLostHostGrantRejectsWithoutConsumingBootstrap() {
        String bootstrap=bootstrap();jdbc.update("DELETE FROM host_grants WHERE host_id=?",host);
        assertThatThrownBy(()->context.getBean(AgentCredentialService.class).register(registration(bootstrap))).isInstanceOf(ApiException.class);
        assertThat(jdbc.queryForObject("SELECT status FROM registration_credentials",String.class)).isEqualTo("ISSUED");
        assertThat(count("agents")).isZero();
        jdbc.update("INSERT INTO host_grants(id,host_id,user_id,recovery_generation,created_by) VALUES (?,?,?,?,?)",UUID.randomUUID(),host,user,generation,user);
        jdbc.update("UPDATE iam_users SET enabled=false WHERE id=?",user);
        assertThatThrownBy(()->context.getBean(AgentCredentialService.class).register(registration(bootstrap))).isInstanceOf(ApiException.class);
        assertThat(count("agents")).isZero();
    }

    @Test void epochsAreIdempotentAndOldHeartbeatCloseCannotReplaceNewConnection() {
        var identity=register();var allocator=context.getBean(AgentEpochAllocator.class);var presence=context.getBean(AgentPresenceService.class);
        var firstRequest=allocation(identity,"gateway-a");var first=allocator.allocate(firstRequest);
        assertThat(allocator.allocate(firstRequest)).isEqualTo(first);
        assertThat(agent(identity).status()).isEqualTo(AgentTypes.Status.OFFLINE);
        assertThat(presence.heartbeat(heartbeat(firstRequest,first.connectionEpoch())).accepted()).isTrue();
        var nextRequest=allocation(identity,"gateway-b");var next=allocator.allocate(nextRequest);
        assertThat(next.connectionEpoch()).isGreaterThan(first.connectionEpoch());
        assertThat(presence.heartbeat(heartbeat(nextRequest,next.connectionEpoch())).accepted()).isTrue();
        assertThat(presence.heartbeat(heartbeat(firstRequest,first.connectionEpoch())).accepted()).isFalse();
        assertThat(presence.close(new AgentTypes.Close(identity.agentId(),firstRequest.gatewayId(),firstRequest.connectionId(),first.connectionEpoch(),generation,"CONNECTION_CLOSED")).accepted()).isFalse();
        assertThat(agent(identity).status()).isEqualTo(AgentTypes.Status.ONLINE);
        assertThatThrownBy(()->allocator.allocate(firstRequest)).isInstanceOf(ApiException.class);
    }

    @Test void concurrentAllocationRetriesReturnOneDurableEpoch() throws Exception {
        var identity=register();var request=allocation(identity,"gateway-a");var allocator=context.getBean(AgentEpochAllocator.class);
        var start=new CountDownLatch(1);
        try (var threads=Executors.newVirtualThreadPerTaskExecutor()) {
            var calls=java.util.stream.IntStream.range(0,12).mapToObj(index->threads.submit(()->{
                start.await();return allocator.allocate(request).connectionEpoch();
            })).toList();start.countDown();
            var epochs=new java.util.HashSet<Long>();for (var call:calls) epochs.add(call.get(20,TimeUnit.SECONDS));
            assertThat(epochs).hasSize(1);
        }
        assertThat(count("agent_epoch_allocations")).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT high_water FROM agent_epoch_allocator",Long.class)).isEqualTo(1);
    }

    @Test void onlyServerHeartbeatSetsOnlineAndThirtySecondBoundaryEmitsOneOfflineEvent() {
        var identity=register();var request=allocation(identity,"gateway-a");long epoch=context.getBean(AgentEpochAllocator.class).allocate(request).connectionEpoch();
        var presence=context.getBean(AgentPresenceService.class);presence.heartbeat(heartbeat(request,epoch));
        Instant received=agent(identity).lastValidHeartbeatAt();assertThat(received).isEqualTo(clock.instant());
        clock.now=received.plusMillis(29999);presence.reconcile();assertThat(agent(identity).status()).isEqualTo(AgentTypes.Status.ONLINE);
        clock.now=received.plusSeconds(30);presence.reconcile();presence.reconcile();presence.reconcile();
        assertThat(agent(identity).status()).isEqualTo(AgentTypes.Status.OFFLINE);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM agent_presence_outbox WHERE status='OFFLINE'",Long.class)).isEqualTo(1);
    }

    @Test void lostRedisRouteCannotResurrectPersistedOnlineAndRotationFencesOldSocket() {
        var identity=register();var allocation=allocation(identity,"gateway-a");long epoch=context.getBean(AgentEpochAllocator.class).allocate(allocation).connectionEpoch();
        var presence=context.getBean(AgentPresenceService.class);presence.heartbeat(heartbeat(allocation,epoch));
        when(routes.current(any())).thenReturn(false);presence.reconcile();assertThat(agent(identity).disconnectReason()).isEqualTo("ROUTE_LOST");
        assertThat(presence.heartbeat(heartbeat(allocation,epoch)).accepted()).isFalse();
        when(routes.current(any())).thenReturn(true);var rotated=context.getBean(AgentManagementService.class).rotate(identity.agentId());
        assertThatThrownBy(()->context.getBean(AgentCredentialService.class).authenticate(new AgentTypes.Authentication(identity.agentId(),identity.credential()))).isInstanceOf(ApiException.class);
        assertThat(presence.heartbeat(heartbeat(allocation,epoch)).accepted()).isFalse();
        assertThat(context.getBean(AgentCredentialService.class).authenticate(new AgentTypes.Authentication(rotated.agentId(),rotated.credential())).agentId()).isEqualTo(identity.agentId());
        context.getBean(AgentManagementService.class).revoke(identity.agentId());
        assertThatThrownBy(()->context.getBean(AgentCredentialService.class).authenticate(new AgentTypes.Authentication(rotated.agentId(),rotated.credential()))).isInstanceOf(ApiException.class);
    }

    @Test void recoveryGenerationInvalidatesOldCredentialsAndEpochAllocatorNeverFallsBack() {
        var identity=register();var request=allocation(identity,"gateway-a");
        when(recovery.current()).thenReturn(new TrustedRecovery.Current(SecuritySecrets.randomToken(),2));
        assertThatThrownBy(()->context.getBean(AgentEpochAllocator.class).allocate(request)).isInstanceOf(ApiException.class);
        assertThat(jdbc.queryForObject("SELECT high_water FROM agent_epoch_allocator",Long.class)).isZero();
        when(recovery.current()).thenReturn(new TrustedRecovery.Current(generation,1));
        jdbc.update("UPDATE agent_epoch_allocator SET high_water=9007199254740991");
        assertThatThrownBy(()->context.getBean(AgentEpochAllocator.class).allocate(request)).isInstanceOf(ApiException.class);
        assertThat(count("agent_epoch_allocations")).isZero();
    }

    @Test void presenceEventFailureRollsBackHeartbeatStateAndAudit() throws Exception {
        var identity=register();var request=allocation(identity,"gateway-a");long epoch=context.getBean(AgentEpochAllocator.class).allocate(request).connectionEpoch();
        long before=count("audit_events");
        try (var connection=migration();var sql=connection.createStatement()) {
            sql.execute("ALTER TABLE "+schema+".agent_presence_outbox ADD CONSTRAINT injected_outbox_failure CHECK(false) NOT VALID");
        }
        assertThatThrownBy(()->context.getBean(AgentPresenceService.class).heartbeat(heartbeat(request,epoch))).isInstanceOf(org.springframework.dao.DataAccessException.class);
        assertThat(agent(identity).status()).isEqualTo(AgentTypes.Status.OFFLINE);
        assertThat(agent(identity).lastValidHeartbeatAt()).isNull();
        assertThat(count("agent_presence_outbox")).isZero();assertThat(count("audit_events")).isEqualTo(before);
    }

    private AgentTypes.Identity register() { return context.getBean(AgentCredentialService.class).register(registration(bootstrap())); }
    private AgentTypes.Agent agent(AgentTypes.Identity identity) { return context.getBean(AgentRepository.class).find(identity.agentId()); }
    private AgentTypes.Registration registration(String token) { return new AgentTypes.Registration(host,token,"test-agent",AgentTypes.Platform.LINUX,List.of("HEARTBEAT","BASIC_INFO","EXEC")); }
    private AgentTypes.Allocation allocation(AgentTypes.Identity identity,String gateway) { return new AgentTypes.Allocation(UUID.randomUUID(),identity.agentId(),identity.credential(),gateway,UUID.randomUUID().toString(),generation); }
    private AgentTypes.HeartbeatRequest heartbeat(AgentTypes.Allocation request,long epoch) {
        return new AgentTypes.HeartbeatRequest(request.agentId(),request.gatewayId(),request.connectionId(),epoch,generation,AgentTypes.Platform.LINUX,"host.invalid","0.1.0",List.of("HEARTBEAT","BASIC_INFO"));
    }
    private String bootstrap() {
        UUID id=UUID.randomUUID();String secret=SecuritySecrets.randomToken();
        jdbc.update("INSERT INTO registration_credentials(id,host_id,secret_digest,recovery_generation,issued_by,issued_at,expires_at) VALUES (?,?,?,?,?,?,?)",
                id,host,SecuritySecrets.sha256(secret),generation,user,Timestamp.from(clock.instant()),Timestamp.from(clock.instant().plusSeconds(600)));
        return "lisreg1."+generation+"."+id+"."+secret;
    }
    private void seed() {
        jdbc.update("INSERT INTO iam_users(id,username,password_hash,recovery_generation) VALUES (?,'agenttester',?,?)",user,"$argon2id$v=19$SYNTHETIC_HASH_NOT_USED_FOR_LOGIN",generation);
        jdbc.update("INSERT INTO iam_user_roles(user_id,role_id) VALUES (?,'00000000-0000-0000-0000-000000000002')",user);
        jdbc.update("INSERT INTO hosts(id,identifier,name,address,platform) VALUES (?,'agent-host','agent host','host.invalid','LINUX')",host);
        jdbc.update("INSERT INTO host_grants(id,host_id,user_id,recovery_generation,created_by) VALUES (?,?,?,?,?)",UUID.randomUUID(),host,user,generation,user);
    }
    private long count(String table) { return jdbc.queryForObject("SELECT count(*) FROM "+table,Long.class); }
    private Connection migration() throws Exception { return DriverManager.getConnection(required("LISOPS_TEST_DB_URL"),required("LISOPS_TEST_DB_MIGRATION_USERNAME"),required("LISOPS_TEST_DB_MIGRATION_PASSWORD")); }
    private static String runtimeRole() { String role=required("LISOPS_TEST_DB_USERNAME");if (!role.matches("[a-z][a-z0-9_]{0,62}")) throw new IllegalArgumentException("Invalid test role");return role; }
    private static String required(String name) { String configured=System.getenv(name);if (configured==null || configured.isBlank()) throw new IllegalStateException("Missing test environment: "+name);return configured; }
    static final class MutableClock extends Clock {
        volatile Instant now;MutableClock(Instant now) { this.now=now; }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
    }
    @Configuration(proxyBeanMethods=false)
    @EnableTransactionManagement
    static class Transactions { @Bean PlatformTransactionManager transactions(JdbcTemplate jdbc) { return new DataSourceTransactionManager(jdbc.getDataSource()); } }
}
