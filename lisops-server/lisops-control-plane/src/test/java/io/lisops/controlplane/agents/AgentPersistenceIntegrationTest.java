package io.lisops.controlplane.agents;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.lisops.contracts.EntityId;
import io.lisops.controlplane.agents.dto.AgentTypes;
import io.lisops.controlplane.agents.mapper.AgentEpochMapper;
import io.lisops.controlplane.agents.mapper.AgentMapper;
import io.lisops.controlplane.agents.mapper.AgentPresenceMapper;
import io.lisops.controlplane.agents.repository.AgentConnectionRepository;
import io.lisops.controlplane.agents.repository.AgentRepository;
import io.lisops.controlplane.agents.service.AgentCredentialService;
import io.lisops.controlplane.agents.service.AgentEpochAllocator;
import io.lisops.controlplane.agents.service.AgentManagementService;
import io.lisops.controlplane.agents.service.AgentPresenceService;
import io.lisops.controlplane.agents.service.AgentRouteVerifier;
import io.lisops.controlplane.agents.service.impl.AgentCredentialServiceImpl;
import io.lisops.controlplane.agents.service.impl.AgentEpochAllocatorImpl;
import io.lisops.controlplane.agents.service.impl.AgentManagementServiceImpl;
import io.lisops.controlplane.agents.service.impl.AgentPresenceServiceImpl;
import io.lisops.controlplane.audit.mapper.AuditMapper;
import io.lisops.controlplane.audit.repository.AuditRepository;
import io.lisops.controlplane.audit.service.impl.AuditWriterImpl;
import io.lisops.controlplane.identity.dto.IdentityDtos;
import io.lisops.controlplane.identity.service.SecurityAccess;
import io.lisops.controlplane.registration.mapper.RegistrationCredentialMapper;
import io.lisops.controlplane.registration.repository.RegistrationCredentialRepository;
import io.lisops.controlplane.registration.service.impl.RegistrationCredentialConsumerImpl;
import io.lisops.controlplane.support.MybatisPersistenceTestSupport;
import io.lisops.foundation.http.ApiException;
import io.lisops.foundation.persistence.id.SnowflakeIds;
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
import static io.lisops.controlplane.support.TestEntityIds.nextId;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 用隔离 PostgreSQL 验证探针注册并发、连接栅栏、在线状态与事务回滚。 */
class AgentPersistenceIntegrationTest {
    private final String generation=SecuritySecrets.randomToken();
    private final EntityId user=nextId();
    private final EntityId host=nextId();
    private final MutableClock clock=new MutableClock(Instant.now().minusSeconds(1).truncatedTo(java.time.temporal.ChronoUnit.MICROS));
    private String schema;
    private HikariDataSource pool;
    private JdbcTemplate jdbc;
    private AnnotationConfigApplicationContext context;
    private TrustedRecovery recovery;
    private AgentRouteVerifier routes;

    /**
     * 创建独立随机 schema 并迁移，通过运行身份连接后初始化测试资产和事务上下文。
     *
     * @throws Exception 隔离数据库、注册凭证夹具或并发测试任务执行失败
     */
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
        pool=new HikariDataSource(config);jdbc=MybatisPersistenceTestSupport.jdbc(pool);seed();configure();
    }

    /**
     * 装配真实事务服务及可控恢复权威、主机权限和路由校验依赖。
     *
     * @throws Exception 解析真实 MyBatis 映射或创建事务测试上下文失败
     */
    private void configure() throws Exception {
        context=new AnnotationConfigApplicationContext();
        context.getEnvironment().getPropertySources().addFirst(new org.springframework.core.env.MapPropertySource("isolated-role",java.util.Map.of("lisops.role","control-plane")));
        context.registerBean(SnowflakeIds.class,()->new SnowflakeIds(pool),definition->definition.setDestroyMethodName("close"));
        context.register(Transactions.class);
        context.registerBean(JdbcTemplate.class,()->jdbc);context.registerBean(Clock.class,()->clock);
        var sql=MybatisPersistenceTestSupport.sqlSession(pool,AgentMapper.class,AgentEpochMapper.class,AgentPresenceMapper.class,
                RegistrationCredentialMapper.class,AuditMapper.class);
        context.registerBean(AgentMapper.class,()->sql.getMapper(AgentMapper.class));
        context.registerBean(AgentEpochMapper.class,()->sql.getMapper(AgentEpochMapper.class));
        context.registerBean(AgentPresenceMapper.class,()->sql.getMapper(AgentPresenceMapper.class));
        context.registerBean(RegistrationCredentialMapper.class,()->sql.getMapper(RegistrationCredentialMapper.class));
        context.registerBean(AuditMapper.class,()->sql.getMapper(AuditMapper.class));
        context.register(AuditRepository.class,AgentConnectionRepository.class);
        recovery=mock(TrustedRecovery.class);when(recovery.current()).thenReturn(new TrustedRecovery.Current(generation,1));
        var manifest=new com.fasterxml.jackson.databind.ObjectMapper().registerModule(new io.lisops.foundation.http.EntityIdJsonModule()).createObjectNode().put("epochHighWaterH",0).put("businessOpen",true);
        when(recovery.snapshot()).thenReturn(new TrustedRecovery.Snapshot(new TrustedRecovery.Current(generation,1),manifest,"0".repeat(64)));
        context.registerBean(TrustedRecovery.class,()->recovery);
        var access=mock(SecurityAccess.class);when(access.current()).thenReturn(new IdentityDtos.Principal(user,"agenttester",Set.of("host:read","credential:issue","credential:revoke"),generation));
        when(access.visibleHostIds()).thenReturn(Set.of(host));context.registerBean(SecurityAccess.class,()->access);
        routes=mock(AgentRouteVerifier.class);when(routes.current(any())).thenReturn(true);context.registerBean(AgentRouteVerifier.class,()->routes);
        context.register(AuditWriterImpl.class,RegistrationCredentialRepository.class,RegistrationCredentialConsumerImpl.class,AgentRepository.class,
                AgentCredentialServiceImpl.class,AgentEpochAllocatorImpl.class,AgentPresenceServiceImpl.class,AgentManagementServiceImpl.class);
        context.refresh();
    }

    /**
     * 关闭本测试上下文和连接池，仅删除本次创建的随机 schema。
     *
     * @throws Exception 隔离数据库、注册凭证夹具或并发测试任务执行失败
     */
    @AfterEach void cleanup() throws Exception {
        if (context!=null) context.close(); if (pool!=null) pool.close();
        if (schema!=null) try (var connection=migration();var sql=connection.createStatement()) { sql.execute("DROP SCHEMA IF EXISTS "+schema+" CASCADE"); }
    }

    /** 无数据库外键时，未消费或缺失的注册绑定仍不能建立探针身份。 */
    @Test void registrationRequiresAnExistingConsumedBinding() {
        var repository=context.getBean(AgentRepository.class);
        var forged=new AgentRepository.NewAgent(nextId(),nextId(),registration("synthetic"),"a".repeat(64),generation,List.of("HEARTBEAT"));
        assertThatThrownBy(()->repository.insert(forged)).isInstanceOf(ApiException.class);
        assertThat(count("agents")).isZero();
    }

    /**
     * 验证二十个并发注册只有一次成功，凭据仅存摘要且有效能力受限。
     *
     * @throws Exception 隔离数据库、注册凭证夹具或并发测试任务执行失败
     */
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

    /** 验证签发者禁用或失去主机授权后注册失败且不消费引导凭证。 */
    @Test void issuerRevocationOrLostHostGrantRejectsWithoutConsumingBootstrap() {
        String bootstrap=bootstrap();jdbc.update("DELETE FROM host_grants WHERE host_id=?",host);
        assertThatThrownBy(()->context.getBean(AgentCredentialService.class).register(registration(bootstrap))).isInstanceOf(ApiException.class);
        assertThat(jdbc.queryForObject("SELECT status FROM registration_credentials",String.class)).isEqualTo("ISSUED");
        assertThat(count("agents")).isZero();
        jdbc.update("INSERT INTO host_grants(id,host_id,user_id,recovery_generation,created_by) VALUES (?,?,?,?,?)",nextId(),host,user,generation,user);
        jdbc.update("UPDATE iam_users SET enabled=false WHERE id=?",user);
        assertThatThrownBy(()->context.getBean(AgentCredentialService.class).register(registration(bootstrap))).isInstanceOf(ApiException.class);
        assertThat(count("agents")).isZero();
    }

    /** 验证幂等分配及新旧连接栅栏，旧心跳和关闭请求不能覆盖新连接。 */
    @Test void epochsAreIdempotentAndOldHeartbeatCloseCannotReplaceNewConnection() {
        var identity=register();var allocator=context.getBean(AgentEpochAllocator.class);var presence=context.getBean(AgentPresenceService.class);
        jdbc.update("UPDATE agent_epoch_allocator SET high_water=200");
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

    /** 验证 Unicode 名称、空原生能力数组、授权分页与并发新心跳的条件保护。 */
    @Test void nativeArraysAndConditionalPresenceKeepRegistrationAndQuerySemantics() {
        var identity=context.getBean(AgentCredentialService.class).register(new AgentTypes.Registration(host,bootstrap(),
                "\u2003agent\u2003",AgentTypes.Platform.LINUX,List.of()));
        var repository=context.getBean(AgentRepository.class);
        assertThat(repository.find(identity.agentId()).name()).isEqualTo("agent");
        assertThat(repository.find(identity.agentId()).capabilities()).isEmpty();
        var filter=new AgentTypes.Filter(1,1,AgentTypes.Status.OFFLINE,"lastValidHeartbeatAt","desc");
        assertThat(repository.page(filter,Set.of()).total()).isZero();
        assertThat(repository.page(filter,Set.of(host)).items()).extracting(AgentTypes.Agent::id).containsExactly(identity.agentId());
        var request=allocation(identity,"gateway-a");
        long epoch=context.getBean(AgentEpochAllocator.class).allocate(request).connectionEpoch();
        context.getBean(AgentPresenceService.class).heartbeat(heartbeat(request,epoch));
        var earlier=repository.find(identity.agentId());
        jdbc.update("UPDATE agents SET last_valid_heartbeat_at=? WHERE id=?",Timestamp.from(clock.instant().plusSeconds(1)),identity.agentId());
        assertThat(repository.markOffline(earlier,"HEARTBEAT_TIMEOUT",clock.instant().plusSeconds(30))).isZero();
        assertThat(repository.find(identity.agentId()).status()).isEqualTo(AgentTypes.Status.ONLINE);
    }

    /**
     * 验证同一分配请求的十二次并发重试只持久化一个代际。
     *
     * @throws Exception 隔离数据库、注册凭证夹具或并发测试任务执行失败
     */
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

    /** 验证上线时间取服务端时钟，恰满三十秒转离线且只产生一次事件。 */
    @Test void onlyServerHeartbeatSetsOnlineAndThirtySecondBoundaryEmitsOneOfflineEvent() {
        var identity=register();var request=allocation(identity,"gateway-a");long epoch=context.getBean(AgentEpochAllocator.class).allocate(request).connectionEpoch();
        var presence=context.getBean(AgentPresenceService.class);presence.heartbeat(heartbeat(request,epoch));
        Instant received=agent(identity).lastValidHeartbeatAt();assertThat(received).isEqualTo(clock.instant());
        clock.now=received.plusMillis(29999);presence.reconcile();assertThat(agent(identity).status()).isEqualTo(AgentTypes.Status.ONLINE);
        clock.now=received.plusSeconds(30);presence.reconcile();presence.reconcile();presence.reconcile();
        assertThat(agent(identity).status()).isEqualTo(AgentTypes.Status.OFFLINE);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM agent_presence_outbox WHERE status='OFFLINE'",Long.class)).isEqualTo(1);
    }

    /** 验证路由丢失阻止旧心跳复活，轮换与撤销均使旧身份和连接失效。 */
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

    /** 验证恢复代际变化或分配器耗尽时直接拒绝，禁止回退或继续分配。 */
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

    /**
     * 注入状态事件写入失败，验证心跳、上线状态与审计一起回滚。
     *
     * @throws Exception 隔离数据库、注册凭证夹具或并发测试任务执行失败
     */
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

    /**
     * 使用当前测试主机和新引导凭证注册一个探针身份。
     *
     * @return 包含本次新凭据明文的身份响应，调用方应安全保存且不得记录日志
     */
    private AgentTypes.Identity register() { return context.getBean(AgentCredentialService.class).register(registration(bootstrap())); }
    /**
     * 读取指定测试身份对应的当前持久化公开状态。
     *
     * @param identity 本测试刚注册或轮换得到的探针身份
     * @return 不含凭据秘密的当前探针资料及平台在线状态
     */
    private AgentTypes.Agent agent(AgentTypes.Identity identity) { return context.getBean(AgentRepository.class).find(identity.agentId()); }
    /**
     * 构造同时声明允许与未开放能力的注册请求。
     *
     * @param token 用于当前测试探针注册的一次性主机引导凭证
     * @return 声明基础能力及未开放执行能力的测试注册请求
     */
    private AgentTypes.Registration registration(String token) { return new AgentTypes.Registration(host,token,"test-agent",AgentTypes.Platform.LINUX,List.of("HEARTBEAT","BASIC_INFO","EXEC")); }
    /**
     * 为指定身份和网关生成独立的连接分配请求。
     *
     * @param identity 本测试刚注册或轮换得到的探针身份
     * @param gateway 测试连接使用的网关实例标识
     * @return 带独立请求标识与连接标识的测试分配请求
     */
    private AgentTypes.Allocation allocation(AgentTypes.Identity identity,String gateway) { return new AgentTypes.Allocation(UUID.randomUUID(),identity.agentId(),identity.credential(),gateway,UUID.randomUUID().toString(),generation); }
    /**
     * 按指定连接代际构造合法基础信息心跳。
     *
     * @param request 带请求标识的连接分配请求，用于幂等重试
     * @param epoch 需要核对或写入的连接代际序号
     * @return 与指定分配请求及代际对应的合法测试心跳
     */
    private AgentTypes.HeartbeatRequest heartbeat(AgentTypes.Allocation request,long epoch) {
        return new AgentTypes.HeartbeatRequest(request.agentId(),request.gatewayId(),request.connectionId(),epoch,generation,AgentTypes.Platform.LINUX,"host.invalid","0.1.0",List.of("HEARTBEAT","BASIC_INFO"));
    }
    /**
     * 直接植入只保存摘要的有效引导凭证，并返回供注册使用的明文。
     *
     * @return 供当前测试主机消费的完整一次性引导凭证
     */
    private String bootstrap() {
        EntityId id=nextId();String secret=SecuritySecrets.randomToken();
        jdbc.update("INSERT INTO registration_credentials(id,host_id,secret_digest,recovery_generation,issued_by,issued_at,expires_at) VALUES (?,?,?,?,?,?,?)",
                id,host,SecuritySecrets.sha256(secret),generation,user,Timestamp.from(clock.instant()),Timestamp.from(clock.instant().plusSeconds(600)));
        return "lisreg2."+generation+"."+id+"."+secret;
    }
    /** 植入拥有签发动作和主机授权的测试用户与主机。 */
    private void seed() {
        jdbc.update("INSERT INTO iam_users(id,username,password_hash,recovery_generation) VALUES (?,'agenttester',?,?)",user,"$argon2id$v=19$SYNTHETIC_HASH_NOT_USED_FOR_LOGIN",generation);
        jdbc.update("INSERT INTO iam_user_roles(user_id,role_id) SELECT ?,id FROM iam_roles WHERE code='OPERATOR'",user);
        jdbc.update("INSERT INTO hosts(id,identifier,name,address,platform) VALUES (?,'agent-host','agent host','host.invalid','LINUX')",host);
        jdbc.update("INSERT INTO host_grants(id,host_id,user_id,recovery_generation,created_by) VALUES (?,?,?,?,?)",nextId(),host,user,generation,user);
    }
    /**
     * 统计当前隔离 schema 中指定测试表的记录数。
     *
     * @param table 由测试代码指定且位于当前隔离 schema 中的表名
     * @return 当前隔离 schema 中指定测试表的记录数量
     */
    private long count(String table) { return jdbc.queryForObject("SELECT count(*) FROM "+table,Long.class); }
    /**
     * 使用测试迁移身份创建管理连接。
     *
     * @return 使用显式迁移身份连接的真实 PostgreSQL 连接，调用方负责关闭
     * @throws Exception 隔离数据库、注册凭证夹具或并发测试任务执行失败
     */
    private Connection migration() throws Exception { return DriverManager.getConnection(required("LISOPS_TEST_DB_URL"),required("LISOPS_TEST_DB_MIGRATION_USERNAME"),required("LISOPS_TEST_DB_MIGRATION_PASSWORD")); }
    /**
     * 校验运行身份为受限数据库标识符，防止测试 schema 授权拼接任意文本。
     *
     * @return 通过合法标识符校验的测试运行数据库角色名
     * @throws IllegalArgumentException 测试运行数据库角色名不符合 SQL 标识符约束
     */
    private static String runtimeRole() { String role=required("LISOPS_TEST_DB_USERNAME");if (!role.matches("[a-z][a-z0-9_]{0,62}")) throw new IllegalArgumentException("Invalid test role");return role; }
    /**
     * 要求明确提供真实集成测试所需环境输入，不使用隐式默认基础设施。
     *
     * @param name 必须存在且非空白的环境变量名称
     * @return 指定必需测试环境变量的原始非空白值
     * @throws IllegalStateException 用例所需的环境变量未配置或为空白
     */
    private static String required(String name) { String configured=System.getenv(name);if (configured==null || configured.isBlank()) throw new IllegalStateException("Missing test environment: "+name);return configured; }
    /** 提供可直接推进的 UTC 测试时钟，以精确验证心跳边界。 */
    static final class MutableClock extends Clock {
        volatile Instant now;
        /**
         * 设置可由测试直接推进的初始时刻。
         *
         * @param now 平台用于时限判断与持久化的当前时刻
         */
        MutableClock(Instant now) { this.now=now; }
        /**
         * 为心跳边界测试固定返回 UTC 时区。
         *
         * @return 固定的 UTC 测试时区
         */
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        /**
         * 保留同一可变时钟实例，使测试时间推进不被时区视图分离。
         *
         * @param zone 需要表示的时区视图，不改变共享测试时刻
         * @return 当前可变时钟自身；此测试时钟始终使用 UTC
         */
        @Override public Clock withZone(ZoneId zone) { return this; }
        /**
         * 返回由测试直接控制的当前时刻。
         *
         * @return 测试可直接推进的当前时刻
         */
        @Override public Instant instant() { return now; }
    }
    /** 为隔离集成测试启用真实数据库事务代理。 */
    @Configuration(proxyBeanMethods=false)
    @EnableTransactionManagement
    static class Transactions {
        /**
         * 将测试 JDBC 数据源交给真实事务管理器，启用跨仓储回滚。
         *
         * @param jdbc 参与当前业务事务的 JDBC 数据库访问入口
         * @return 基于测试数据源的真实 JDBC 事务管理器
         */
        @Bean PlatformTransactionManager transactions(JdbcTemplate jdbc) { return new DataSourceTransactionManager(jdbc.getDataSource()); } }
}
