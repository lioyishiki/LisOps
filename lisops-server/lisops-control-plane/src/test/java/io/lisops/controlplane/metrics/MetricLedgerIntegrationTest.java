package io.lisops.controlplane.metrics;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariDataSource;
import io.lisops.contracts.EntityId;
import io.lisops.controlplane.agents.service.AgentRouteVerifier;
import io.lisops.controlplane.audit.service.HostOperationChangeWriter;
import io.lisops.controlplane.metrics.dto.MetricQueryTypes;
import io.lisops.controlplane.metrics.dto.MetricRegistrationTypes;
import io.lisops.controlplane.metrics.integration.VmMetricsClient;
import io.lisops.controlplane.metrics.mapper.MetricDimensionMapper;
import io.lisops.controlplane.metrics.mapper.MetricDiscardMapper;
import io.lisops.controlplane.metrics.mapper.MetricIdentityMapper;
import io.lisops.controlplane.metrics.mapper.MetricReceiptMapper;
import io.lisops.controlplane.metrics.repository.MetricReceiptRepository;
import io.lisops.controlplane.metrics.service.MetricDimensionRegistry;
import io.lisops.controlplane.metrics.service.MetricDiscardService;
import io.lisops.controlplane.metrics.service.MetricIngestionService;
import io.lisops.controlplane.metrics.service.impl.MetricDimensionRegistryImpl;
import io.lisops.controlplane.metrics.service.impl.MetricDiscardServiceImpl;
import io.lisops.controlplane.metrics.service.impl.MetricIdentityGuard;
import io.lisops.controlplane.metrics.service.impl.MetricIngestionServiceImpl;
import io.lisops.controlplane.metrics.service.impl.MetricOriginVerifier;
import io.lisops.controlplane.metrics.service.impl.MetricQualityJoiner;
import io.lisops.controlplane.metrics.validation.MetricPointIdentity;
import io.lisops.controlplane.support.MybatisPersistenceTestSupport;
import io.lisops.foundation.integration.DependencyProperties;
import io.lisops.foundation.metrics.MetricCatalog;
import io.lisops.foundation.metrics.MetricTypes;
import io.lisops.foundation.security.TrustedRecovery;
import java.net.URI;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import static io.lisops.controlplane.support.TestEntityIds.nextId;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 使用显式隔离 PG schema 和真实 VM 做开发自检，不证明长期容量或阶段验收。 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIfEnvironmentVariable(named="LISOPS_METRICS_TEST_JDBC_URL",matches="jdbc:postgresql:.*")
class MetricLedgerIntegrationTest {
    private final String schema="lisops_metrics_test_"+UUID.randomUUID().toString().replace("-","");
    private final String generation="a".repeat(43);
    private final MetricTypes.Series series=new MetricTypes.Series("lisops_host_cpu_utilization_percent_v1",Map.of());
    private JdbcTemplate admin;
    private HikariDataSource source;
    private JdbcTemplate jdbc;
    private MetricReceiptRepository receipts;
    private MetricDimensionRegistry registry;
    private MetricIdentityGuard identities;
    private VmMetricsClient vm;
    private MetricOriginVerifier origins;
    private MetricIngestionService ingestion;
    private MetricDiscardService discards;
    private EntityId host;
    private EntityId agent;
    private EntityId binding;

    /**
     * 在随机独立 schema 中应用全部正式迁移，网络地址与凭据仅从显式测试环境注入。
     * @throws Exception 真实 MyBatis-Plus 会话、正式 SQL 映射或隔离数据库初始化失败
     */
    @BeforeAll void initialize() throws Exception {
        String url=System.getenv("LISOPS_METRICS_TEST_JDBC_URL");
        String username=System.getenv("LISOPS_METRICS_TEST_USER"); String password=System.getenv("LISOPS_METRICS_TEST_PASSWORD");
        admin=MybatisPersistenceTestSupport.jdbc(new DriverManagerDataSource(url,username,password));
        admin.execute("CREATE SCHEMA "+schema);
        source=new HikariDataSource();
        source.setJdbcUrl(url+(url.contains("?") ? "&" : "?")+"currentSchema="+schema);
        source.setUsername(username); source.setPassword(password); source.setMaximumPoolSize(8); source.setMinimumIdle(0);
        Flyway.configure().dataSource(source).schemas(schema).locations("classpath:db/migration").load().migrate();
        jdbc=MybatisPersistenceTestSupport.jdbc(source);
        var sql=MybatisPersistenceTestSupport.sqlSession(source,MetricIdentityMapper.class,MetricDimensionMapper.class,
                MetricReceiptMapper.class,MetricDiscardMapper.class);
        var recovery=mock(TrustedRecovery.class); when(recovery.current()).thenReturn(new TrustedRecovery.Current(generation,1));
        var routes=mock(AgentRouteVerifier.class); when(routes.current(any())).thenReturn(true);
        identities=new MetricIdentityGuard(sql.getMapper(MetricIdentityMapper.class),recovery,routes);
        var transactions=new TransactionTemplate(new DataSourceTransactionManager(source));
        registry=new MetricDimensionRegistryImpl(sql.getMapper(MetricDimensionMapper.class),transactions,identities,mock(HostOperationChangeWriter.class));
        receipts=new MetricReceiptRepository(sql.getMapper(MetricReceiptMapper.class),transactions,registry,identities);
        var dependencies=new DependencyProperties(null,null,null,null,new DependencyProperties.Metrics(URI.create(System.getenv("LISOPS_METRICS_TEST_VM_ENDPOINT")),Duration.ofSeconds(2)),null);
        vm=new VmMetricsClient(dependencies,new ObjectMapper().registerModule(new io.lisops.foundation.http.EntityIdJsonModule())); origins=new MetricOriginVerifier(vm);
        ingestion=new MetricIngestionServiceImpl(identities,receipts,vm,origins);
        discards=new MetricDiscardServiceImpl(sql.getMapper(MetricDiscardMapper.class),transactions,identities,new ObjectMapper().registerModule(new io.lisops.foundation.http.EntityIdJsonModule()));
    }

    /** 每例使用不同真实数据库身份；签名清单和 Redis 路由仅作为明确的外部权威 fixture。 */
    @BeforeEach void seedIdentity() {
        host=nextId(); agent=nextId(); binding=nextId();
        EntityId actor=nextId(); EntityId credential=nextId();
        jdbc.update("INSERT INTO iam_users(id,username,password_hash,recovery_generation) VALUES (?,?,?,?)",actor,"fixture_"+actor.toString().replace("-",""),"$argon2id$v=19$fixture",generation);
        jdbc.update("INSERT INTO hosts(id,identifier,name,address,platform) VALUES (?,?,?,'fixture.invalid','LINUX')",host,"fixture_"+host,"fixture");
        jdbc.update("""
                WITH timing AS (SELECT clock_timestamp() AS stamp)
                INSERT INTO registration_credentials(id,host_id,secret_digest,recovery_generation,status,issued_by,issued_at,expires_at,consumed_at)
                SELECT ?,?,repeat('a',64),?,'CONSUMED',?,stamp,stamp+interval '10 minutes',stamp FROM timing
                """,credential,host,generation,actor);
        jdbc.update("INSERT INTO registration_bindings(id,credential_id,host_id,recovery_generation,bound_at) VALUES (?,?,?,?,clock_timestamp())",binding,credential,host,generation);
        jdbc.update("""
                INSERT INTO agents(id,host_id,binding_id,name,platform,secret_digest,recovery_generation,connection_epoch,gateway_id,connection_id,connection_credential_version)
                VALUES (?,?,?,'fixture','LINUX',repeat('a',64),?,1,'fixture-gateway','fixture-connection',1)
                """,agent,host,binding,generation);
    }

    /**
     * 真实写入和原点确认后才成功，同点换 sampleId 不产生第二个逻辑点。
     *
     * @throws Exception 写入、读回真实 VM 原点或等待持久确认失败
     */
    @Test void exactOriginConfirmationAndStableIdentity() throws Exception {
        long timestamp=receipts.databaseNow().minusSeconds(1).toEpochMilli();
        var sample=sample(timestamp,25);
        assertThat(awaitStored(sample).status()).isEqualTo(MetricTypes.AckStatus.STORED);
        var samePoint=new MetricTypes.Sample(UUID.randomUUID(),sample.metric(),sample.dimensions(),timestamp,25.0,1000,MetricTypes.Availability.AVAILABLE,null);
        assertThat(ingestion.ingest(request(samePoint)).points().getFirst().status()).isEqualTo(MetricTypes.AckStatus.STORED);
        var changed=sample(timestamp,26);
        assertThat(ingestion.ingest(request(changed)).points().getFirst().status()).isEqualTo(MetricTypes.AckStatus.REJECTED);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM metric_point_keys WHERE agent_id=?",Long.class,agent)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM information_schema.columns WHERE table_schema=? AND table_name IN ('metric_receipts','metric_point_keys') AND column_name IN ('value','measurement','metric_value')",Long.class,schema)).isZero();
    }

    /**
     * 实际失败 CPU 浮点可确认和进入曲线，原值仅差一个 ULP 的重传仍永久拒绝。
     *
     * @throws Exception 写入、读回真实 VM 原点或等待持久确认失败
     */
    @Test void realCpuFloatConfirmsWithoutWeakeningOriginalContentConflict() throws Exception {
        var cpu=sample(receipts.databaseNow().minusSeconds(1).toEpochMilli(),7.202400800266756);
        assertThat(awaitStored(cpu).status()).isEqualTo(MetricTypes.AckStatus.STORED);
        var canonical=MetricPointIdentity.series(host,agent,series);
        var point=MetricPointIdentity.point(canonical,cpu.collectedAt());
        var confirmed=receipts.find(point.key()).getFirst();
        assertThat(confirmed.contentHash()).isEqualTo(MetricPointIdentity.contentHash(point,cpu.value()));
        assertThat(confirmed.storageHash()).isNotNull().isNotEqualTo(confirmed.contentHash());
        var changed=sample(cpu.collectedAt(),Math.nextUp(cpu.value()));
        assertThat(ingestion.ingest(request(changed)).points().getFirst().status()).isEqualTo(MetricTypes.AckStatus.REJECTED);
        var originals=vm.read(new VmMetricsClient.Read(List.of(canonical),cpu.collectedAt(),cpu.collectedAt()+1));
        assertThat(new MetricQualityJoiner().join(series,originals,List.of(confirmed)).points()).hasSize(1);
    }

    /**
     * 旧浮点未决账不被误判冲突，只有合法原 payload 重传才能补齐存储摘要并确认。
     *
     * @throws Exception 写入、读回真实 VM 原点或等待持久确认失败
     */
    @Test void legacyFloatPendingRequiresOriginalReplayBeforeConfirmation() throws Exception {
        var legacy=historical(receipts.databaseNow().minusSeconds(20),"PENDING",7.202400800266756);
        vm.write(legacy.point(),7.202400800266756);
        assertThat(awaitOrigin(legacy)).isEqualTo(MetricOriginVerifier.Outcome.UNVERIFIABLE_LEGACY);
        assertThat(receipts.find(legacy.point().key()).getFirst().storageHash()).isNull();
        var acknowledgement=awaitStored(sample(legacy.point().collectedAt(),7.202400800266756));
        var afterReplay=receipts.find(legacy.point().key()).getFirst();
        assertThat(acknowledgement.status()).withFailMessage("legacy replay ack=%s receiptStatus=%s receiptReason=%s storageHash=%s version=%s",
                acknowledgement.reason(),afterReplay.status(),afterReplay.reason(),afterReplay.storageHash(),afterReplay.version())
                .isEqualTo(MetricTypes.AckStatus.STORED);
        assertThat(receipts.find(legacy.point().key()).getFirst().storageHash()).isNotNull();
        assertThatThrownBy(()->jdbc.update("UPDATE metric_point_keys SET storage_hash=repeat('b',64) WHERE point_key=?",legacy.point().key()))
                .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
        assertThatThrownBy(()->jdbc.update("UPDATE metric_point_keys SET content_hash=repeat('b',64) WHERE point_key=?",legacy.point().key()))
                .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
    }

    /**
     * 批量确认保留逐点期限、版本和凭据栅栏，不能将过期、旧版本或轮换身份误确认为成功。
     *
     * @throws Exception 写入、读回真实 VM 原点或等待持久确认失败
     */
    @Test void boundedBatchConfirmationPreservesIndependentCasFences() throws Exception {
        var active=historical(receipts.databaseNow().minusSeconds(1),"PENDING",25);
        vm.write(active.point(),25);
        assertThat(awaitOrigin(active)).isEqualTo(MetricOriginVerifier.Outcome.MATCH);
        seedIdentity();
        var expired=historical(receipts.databaseNow().minusSeconds(901),"PENDING",26);
        receipts.expire(expired.point().key());
        seedIdentity();
        var stale=historical(receipts.databaseNow().minusSeconds(1),"PENDING",27);
        receipts.schedule(stale,"VM_ABSENT_AT_CHECK","ABSENT_AT_CHECK");
        seedIdentity();
        var rotated=historical(receipts.databaseNow().minusSeconds(1),"PENDING",28);
        jdbc.update("UPDATE agents SET credential_version=credential_version+1 WHERE id=?",agent);

        var committed=receipts.confirmBatch(List.of(active,expired,stale,rotated)).stream()
                .collect(java.util.stream.Collectors.toMap(receipt->receipt.point().key(),MetricReceiptRepository.Receipt::status));
        assertThat(committed).containsEntry(active.point().key(),"CONFIRMED").containsEntry(expired.point().key(),"REJECTED")
                .containsEntry(stale.point().key(),"PENDING").containsEntry(rotated.point().key(),"PENDING");
        assertThat(receipts.confirmBatch(List.of())).isEmpty();
        assertThatThrownBy(()->receipts.confirmBatch(java.util.Collections.nCopies(21,active))).isInstanceOf(IllegalArgumentException.class);
    }

    /** 混批隔离原值、维度、关联和真实数据库错误，失败点的系列与身份预留全部回滚。 */
    @Test void batchReservationSavepointsPreserveLaterPointsAndOriginalHashes() {
        long timestamp=receipts.databaseNow().minusSeconds(1).toEpochMilli();
        var first=sample(timestamp,7.202400800266756);
        var changed=sample(timestamp,Math.nextUp(first.value()));
        var unregistered=new MetricTypes.Sample(UUID.randomUUID(),"lisops_host_disk_used_bytes_v1",Map.of("mount","not_registered"),
                timestamp+3,12d,1000,MetricTypes.Availability.AVAILABLE,null);
        var reusedAssociation=new MetricTypes.Sample(first.sampleId(),"lisops_host_memory_total_bytes_v1",Map.of(),
                timestamp+5,123d,1000,MetricTypes.Availability.AVAILABLE,null);
        var databaseFailure=new MetricTypes.Sample(null,"lisops_host_memory_available_bytes_v1",Map.of(),
                timestamp+7,456d,1000,MetricTypes.Availability.AVAILABLE,null);
        var samples=List.of(first,changed,sample(timestamp+2,8),unregistered,sample(timestamp+4,9),
                reusedAssociation,sample(timestamp+6,10),databaseFailure,sample(timestamp+8,11));
        var reservations=samples.stream().map(this::reservation).toList();
        var before=registry.budget(host,agent);

        var reserved=receipts.reserveBatch(reservations);

        assertThat(reserved).hasSize(9);
        for (int index:List.of(0,2,4,6,8)) {
            assertThat(reserved.get(index).failure()).isNull();
            assertThat(reserved.get(index).receipt().status()).isEqualTo("PENDING");
            assertThat(receipts.find(reservations.get(index).point().key())).hasSize(1);
        }
        assertThat(reserved.get(1).failure()).isInstanceOf(io.lisops.foundation.http.ApiException.class)
                .extracting(failure->((io.lisops.foundation.http.ApiException)failure).code()).isEqualTo("METRIC_POINT_CONFLICT");
        assertThat(reserved.get(3).failure()).isInstanceOf(io.lisops.foundation.http.ApiException.class)
                .extracting(failure->((io.lisops.foundation.http.ApiException)failure).code()).isEqualTo("METRIC_DIMENSION_NOT_REGISTERED");
        assertThat(reserved.get(5).failure()).isInstanceOf(io.lisops.foundation.http.ApiException.class)
                .extracting(failure->((io.lisops.foundation.http.ApiException)failure).code()).isEqualTo("METRIC_POINT_CONFLICT");
        assertThat(reserved.get(7).failure()).isInstanceOf(DataAccessException.class);
        for (int index:List.of(1,3,5,7)) assertThat(reserved.get(index).receipt()).isNull();
        for (int index:List.of(3,5,7)) assertThat(receipts.find(reservations.get(index).point().key())).isEmpty();
        var persisted=receipts.find(reservations.getFirst().point().key()).getFirst();
        assertThat(persisted.contentHash()).isEqualTo(reservations.getFirst().hash()).isNotEqualTo(reservations.get(1).hash());
        assertThat(persisted.storageHash()).isEqualTo(reservations.get(1).storageHash());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM metric_sample_associations WHERE agent_id=?",Long.class,agent)).isEqualTo(5);
        assertThat(jdbc.queryForObject("SELECT point_key FROM metric_sample_associations WHERE agent_id=? AND sample_id=?",String.class,agent,first.sampleId()))
                .isEqualTo(reservations.getFirst().point().key());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM metric_sample_associations WHERE agent_id=? AND sample_id IN (?,?)",Long.class,
                agent,changed.sampleId(),unregistered.sampleId())).isZero();
        var after=registry.budget(host,agent);
        assertThat(after.perAgentSeries()).isEqualTo(before.perAgentSeries()+1);
        assertThat(after.fleetHostSeries()).isEqualTo(before.fleetHostSeries()+1);
        assertThat(after.pendingRows()).isEqualTo(before.pendingRows()+5);
    }

    /** 空批次无副作用，二十一点在任何预留前被拒绝，二十个合法点可以一次提交。 */
    @Test void batchReservationBoundsPreserveEmptyAndTwentyPointLimit() {
        long timestamp=receipts.databaseNow().minusSeconds(1).toEpochMilli();
        var first=reservation(sample(timestamp,1));
        assertThat(receipts.reserveBatch(List.of())).isEmpty();
        assertThatThrownBy(()->receipts.reserveBatch(java.util.Collections.nCopies(21,first))).isInstanceOf(IllegalArgumentException.class);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM metric_point_keys WHERE agent_id=?",Long.class,agent)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM metric_series_registry WHERE agent_id=?",Long.class,agent)).isZero();
        List<MetricReceiptRepository.Reserve> batch=new ArrayList<>();
        for (int index=0;index<20;index++) batch.add(reservation(sample(timestamp+index,index+1)));
        var reserved=receipts.reserveBatch(batch);
        assertThat(reserved).hasSize(20).allSatisfy(reservation->{
            assertThat(reservation.failure()).isNull();
            assertThat(reservation.receipt()).isNotNull();
        });
        assertThat(jdbc.queryForObject("SELECT count(*) FROM metric_point_keys WHERE agent_id=?",Long.class,agent)).isEqualTo(20);
    }

    /**
     * 从测试原始采样构造与生产相同的双摘要预留，非法关联仅用于真实 DB 回滚边界。
     * @param sample 测试单点观测
     * @return 不持有指标数值的预留输入
     */
    private MetricReceiptRepository.Reserve reservation(MetricTypes.Sample sample) {
        var definition=new MetricTypes.Series(sample.metric(),sample.dimensions());
        var point=MetricPointIdentity.point(MetricPointIdentity.series(host,agent,definition),sample.collectedAt());
        return new MetricReceiptRepository.Reserve(request(sample),sample.sampleId(),definition,point,
                MetricPointIdentity.contentHash(point,sample.value()),sample.sampleAgeMs(),MetricPointIdentity.storageHash(point,sample.value()));
    }

    /**
     * 四个并发接收工人实际处理 11 台、20 系列、五分钟合成年龄的 4400 个浮点点。
     * 该开发自检覆盖真实 PG/VM 接收与核账；不替代 WSS 真断网、长稳态或整阶段验收。
     * @throws Exception 真实依赖失败、点被拒绝或 120 秒内没有全部确认
     */
    @Test void fourWorkersConfirm4400BackfillPointsWithin120Seconds() throws Exception {
        List<MetricTypes.Ingest> backlogs=new ArrayList<>();
        for (int index=0;index<11;index++) {
            seedIdentity();
            registry.register(host,new MetricRegistrationTypes.Register(agent,"mount","root","/","fixture-disk",null));
            registry.register(host,new MetricRegistrationTypes.Register(agent,"device","aggregate","aggregate","fixture-network",null));
            backlogs.add(backlog());
        }
        long started=System.nanoTime();
        long deadline=started+Duration.ofSeconds(120).toNanos();
        try {
            try (var workers=Executors.newFixedThreadPool(4)) {
                List<Callable<Integer>> uploads=backlogs.stream().map(backlog->(Callable<Integer>)()->uploadBacklog(backlog,deadline)).toList();
                var completions=workers.invokeAll(uploads,120,TimeUnit.SECONDS);
                int confirmed=0;
                for (var completion:completions) confirmed+=completion.get();
                assertThat(confirmed).isEqualTo(4400);
            }
            long elapsedMs=Duration.ofNanos(System.nanoTime()-started).toMillis();
            assertThat(elapsedMs).isLessThan(120000);
            for (var backlog:backlogs) {
                assertThat(jdbc.queryForObject("SELECT count(*) FROM metric_point_keys k JOIN metric_receipts r USING(point_key,first_received_at) WHERE k.agent_id=? AND r.status='CONFIRMED'",Long.class,backlog.agentId())).isEqualTo(400);
                assertThat(jdbc.queryForObject("SELECT count(*) FROM metric_sample_associations WHERE agent_id=?",Long.class,backlog.agentId())).isEqualTo(400);
            }
            System.out.println("metric.catchup.selfcheck available=4400 confirmed=4400 workers=4 elapsedMs="+elapsedMs);
        } finally { printBacklogAccounting(backlogs,started); }
    }

    /**
     * 无论成功、超时或工作线程异常，均输出最终实际接收分母，避免只留下取消异常。
     * @param backlogs 本例十一台探针的固定缓存快照
     * @param started 本例单调开始时刻，诊断耗时不改变原有验收门槛
     */
    private void printBacklogAccounting(List<MetricTypes.Ingest> backlogs,long started) {
        long elapsedMs=Duration.ofNanos(System.nanoTime()-started).toMillis();
        for (var backlog:backlogs) {
            try {
                var counts=jdbc.queryForMap("""
                        SELECT count(*) AS ledger,count(*) FILTER(WHERE r.status='CONFIRMED') AS confirmed,
                          count(*) FILTER(WHERE r.status='PENDING') AS pending,count(*) FILTER(WHERE r.status='REJECTED') AS rejected
                        FROM metric_point_keys k JOIN metric_receipts r USING(point_key,first_received_at) WHERE k.agent_id=?
                        """,backlog.agentId());
                System.out.println("metric.catchup.accounting agent="+backlog.agentId()+" expected="+backlog.samples().size()
                        +" counts="+counts+" snapshotElapsedMs="+elapsedMs);
            } catch (DataAccessException unavailable) {
                System.out.println("metric.catchup.accounting agent="+backlog.agentId()+" expected="+backlog.samples().size()
                        +" unavailable="+unavailable.getClass().getSimpleName()+" snapshotElapsedMs="+elapsedMs);
            }
        }
    }

    /**
     * 使用正式 20 系列目录构造五分钟合成缓存，每点保留独立 sampleId 和采样毫秒。
     * @return 当前探针的 400 点补传请求
     */
    private MetricTypes.Ingest backlog() {
        long now=receipts.databaseNow().toEpochMilli();
        List<MetricTypes.Sample> samples=new ArrayList<>();
        var definitions=MetricCatalog.all().stream().filter(definition->!definition.name().endsWith("bytes_per_second_v1")).toList();
        assertThat(definitions).hasSize(20);
        for (int cycle=0;cycle<20;cycle++) {
            long age=300000L-cycle*15000L;
            for (var definition:definitions) {
                Map<String,String> dimensions=definition.dimensions().contains("mount") ? Map.of("mount","root")
                        : definition.dimensions().contains("device") ? Map.of("device","aggregate") : Map.of();
                samples.add(new MetricTypes.Sample(UUID.randomUUID(),definition.name(),dimensions,now-age,
                        7.202400800266756+cycle/100.0,age,MetricTypes.Availability.AVAILABLE,null));
            }
        }
        return new MetricTypes.Ingest(host,agent,1,"fixture-gateway","fixture-connection",1,generation,List.copyOf(samples));
    }

    /**
     * 单探针按最多 200 点重传，只有持久 STORED 才从测试待发送集合移除。
     * @param backlog 不可变当前身份与合成采样
     * @param deadline 所有探针共用的 120 秒单调期限
     * @return 持久确认点数
     * @throws InterruptedException 等待异步 VM 可见时被测试运行器中断
     */
    private int uploadBacklog(MetricTypes.Ingest backlog,long deadline) throws InterruptedException {
        List<MetricTypes.Sample> pending=new ArrayList<>(backlog.samples());
        while (!pending.isEmpty() && System.nanoTime()<deadline) {
            var batch=List.copyOf(pending.subList(0,Math.min(200,pending.size())));
            var request=new MetricTypes.Ingest(backlog.hostId(),backlog.agentId(),backlog.connectionEpoch(),backlog.gatewayId(),
                    backlog.connectionId(),backlog.credentialVersion(),backlog.recoveryGeneration(),batch);
            var acknowledgements=ingestion.ingest(request).points();
            assertThat(acknowledgements).hasSize(batch.size());
            for (var acknowledgement:acknowledgements) {
                assertThat(acknowledgement.status()).withFailMessage("补传点被拒绝：%s",acknowledgement.reason())
                        .isIn(MetricTypes.AckStatus.STORED,MetricTypes.AckStatus.RETRY);
                if (acknowledgement.status()==MetricTypes.AckStatus.STORED) pending.removeIf(sample->sample.sampleId().equals(acknowledgement.sampleId()));
            }
            if (!pending.isEmpty()) Thread.sleep(250);
        }
        assertThat(pending).as("120 秒后仍未持久确认的补传点").isEmpty();
        return backlog.samples().size();
    }

    /**
     * 原 payload 已不可重传时仍可只读确认已经写入的原点，不重新写入。
     *
     * @throws Exception 写入、读回真实 VM 原点或等待持久确认失败
     */
    @Test void readonlyReconciliationAfterRetryWindow() throws Exception {
        Instant first=receipts.databaseNow().minusSeconds(720);
        var receipt=historical(first,"PENDING",30);
        vm.write(receipt.point(),30);
        assertThat(awaitOrigin(receipt)).isEqualTo(MetricOriginVerifier.Outcome.MATCH);
        assertThat(receipts.confirm(receipt)).isTrue();
        var confirmed=receipts.find(receipt.point().key()).getFirst();
        assertThat(confirmed.status()).isEqualTo("CONFIRMED");
        assertThat(confirmed.firstReceivedAt()).isEqualTo(first);
        var point=new MetricQueryTypes.ConfirmedPoint(series,receipt.point().collectedAt(),30,first,0,confirmed.firstConfirmedAt(),confirmed.quality());
        assertThat(point.realtimeEligible()).isFalse();
    }

    /**
     * 读回早于到期、确认提交晚于到期时，只能持久拒绝，终态不能复活。
     *
     * @throws Exception 写入或读回 VM 原点失败，或等待数据库截止时间时被中断
     */
    @Test void databaseDeadlineRejectsLateConfirmation() throws Exception {
        Instant first=receipts.databaseNow().minusSeconds(885);
        var receipt=historical(first,"PENDING",40);
        vm.write(receipt.point(),40);
        assertThat(awaitOrigin(receipt)).isEqualTo(MetricOriginVerifier.Outcome.MATCH);
        assertThat(receipts.databaseNow()).isBefore(receipt.hardDeadline());
        long remaining=Duration.between(receipts.databaseNow(),receipt.hardDeadline()).toMillis();
        if (remaining>=0) Thread.sleep(remaining+25);
        assertThat(receipts.confirm(receipt)).isFalse();
        var rejected=receipts.find(receipt.point().key()).getFirst();
        assertThat(rejected.status()).isEqualTo("REJECTED"); assertThat(rejected.reason()).isEqualTo("UNCONFIRMED_EXPIRED");
        assertThat(receipts.confirm(rejected)).isFalse();
        assertThat(new MetricQualityJoiner().join(series,List.of(new VmMetricsClient.RawPoint(receipt.point().labels(),receipt.point().collectedAt(),40)),List.of(rejected)).points()).isEmpty();
    }

    /**
     * 轮换后的旧凭据预留不能被后台确认，VM 中残留点也不能成为查询值。
     *
     * @throws Exception 写入、读回真实 VM 原点或等待持久确认失败
     */
    @Test void rotatedIdentityCannotConfirmPendingReceipt() throws Exception {
        Instant first=receipts.databaseNow().minusSeconds(1);
        var receipt=historical(first,"PENDING",50); vm.write(receipt.point(),50);
        jdbc.update("UPDATE agents SET credential_version=credential_version+1 WHERE id=?",agent);
        assertThat(receipts.confirm(receipt)).isFalse();
        assertThat(receipts.find(receipt.point().key()).getFirst().status()).isEqualTo("PENDING");
    }

    /** 保护期后的终态先审计再清理，清除墓碑不允许七天外原点复活。 */
    @Test void terminalCleanupLeavesValueFreeAudit() {
        Instant first=receipts.databaseNow().minusSeconds(605401);
        var receipt=historical(first,"CONFIRMED",60);
        jdbc.update("INSERT INTO metric_sample_associations(agent_id,sample_id,point_key) VALUES (?,?,?)",agent,UUID.randomUUID(),receipt.point().key());
        assertThat(receipts.cleanupBatch()).isGreaterThanOrEqualTo(1);
        assertThat(receipts.find(receipt.point().key())).isEmpty();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM metric_receipts WHERE point_key=?",Long.class,receipt.point().key())).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM metric_sample_associations WHERE point_key=?",Long.class,receipt.point().key())).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM metric_terminal_audits WHERE agent_id=?",Long.class,agent)).isEqualTo(1);
        assertThatThrownBy(()->MetricReceiptRepository.validateTimestamp(receipt.point().collectedAt(),receipts.databaseNow())).isInstanceOf(io.lisops.foundation.http.ApiException.class);
    }

    /** 无物理外键时显式清理过期摘要/系列的子记录，未过期摘要和损失点保持有效。 */
    @Test void auxiliaryCleanupRemovesDependentsWithoutDatabaseCascades() {
        assertThat(jdbc.queryForObject("SELECT count(*) FROM pg_constraint WHERE contype='f' AND connamespace=?::regnamespace",Long.class,schema)).isZero();
        long timestamp=receipts.databaseNow().minusSeconds(1).toEpochMilli();
        var unavailable=new MetricTypes.Sample(UUID.randomUUID(),series.metric(),Map.of(),timestamp,null,1000,MetricTypes.Availability.UNAVAILABLE,"COLLECTOR_TIMEOUT");
        assertThat(ingestion.ingest(request(unavailable)).points().getFirst().status()).isEqualTo(MetricTypes.AckStatus.UNAVAILABLE);
        UUID spool=UUID.randomUUID();
        for (int sequence=1;sequence<=2;sequence++) {
            var summary=new MetricTypes.LossSummary(spool,sequence,List.of(new MetricTypes.LostPoint(UUID.randomUUID(),"e".repeat(64))),1,"TTL_EXPIRED",timestamp,timestamp,false,0);
            assertThat(discards.receive(discardRequest(summary)).received()).isTrue();
        }
        jdbc.update("UPDATE metric_discard_summaries SET expires_at=clock_timestamp()-interval '1 second' WHERE agent_id=? AND loss_seq=1",agent);
        jdbc.update("UPDATE metric_series_registry SET retain_until=clock_timestamp()-interval '1 second' WHERE agent_id=?",agent);
        assertThat(receipts.cleanupAuxiliary()).isGreaterThanOrEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM metric_availability WHERE series_key=?",Long.class,MetricPointIdentity.series(host,agent,series).key())).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM metric_series_registry WHERE agent_id=?",Long.class,agent)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM metric_discard_summaries WHERE agent_id=?",Long.class,agent)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM metric_discard_points WHERE agent_id=? AND loss_seq=1",Long.class,agent)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM metric_discard_points WHERE agent_id=? AND loss_seq=2",Long.class,agent)).isEqualTo(1);
    }

    /**
     * 不可用原因有持久来源且不创建值点，恢复确认后不再显示旧原因。
     *
     * @throws Exception 写入、读回真实 VM 原点或等待持久确认失败
     */
    @Test void unavailableReasonIsValueFreeAndClearedOnlyByConfirmedNewPoint() throws Exception {
        long timestamp=receipts.databaseNow().minusSeconds(1).toEpochMilli();
        var unavailable=new MetricTypes.Sample(UUID.randomUUID(),series.metric(),Map.of(),timestamp,null,1000,
                MetricTypes.Availability.UNAVAILABLE,"COLLECTOR_TIMEOUT");
        assertThat(ingestion.ingest(request(unavailable)).points().getFirst().status()).isEqualTo(MetricTypes.AckStatus.UNAVAILABLE);
        String key=MetricPointIdentity.series(host,agent,series).key();
        assertThat(receipts.unavailableReasons(key,timestamp-1,timestamp+2)).containsExactly("COLLECTOR_TIMEOUT");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM metric_point_keys WHERE agent_id=?",Long.class,agent)).isZero();
        assertThat(awaitStored(sample(timestamp+1,25)).status()).isEqualTo(MetricTypes.AckStatus.STORED);
        assertThat(receipts.unavailableReasons(key,timestamp-1,timestamp+2)).isEmpty();
    }

    /** 摘要重复幂等、内容冲突拒绝；未知损失永远不改变点的 PENDING 状态。 */
    @Test void discardSummaryIsOrthogonalAndUnknownLossIsExplicit() {
        var receipt=historical(receipts.databaseNow().minusSeconds(1),"PENDING",35);
        UUID sampleId=UUID.randomUUID();
        jdbc.update("INSERT INTO metric_sample_associations(agent_id,sample_id,point_key) VALUES (?,?,?)",agent,sampleId,receipt.point().key());
        UUID spool=UUID.randomUUID();
        long timestamp=receipt.point().collectedAt();
        var summary=new MetricTypes.LossSummary(spool,1,List.of(new MetricTypes.LostPoint(sampleId,receipt.point().key())),1,
                "TTL_EXPIRED",timestamp,timestamp,false,0);
        assertThat(discards.receive(discardRequest(summary))).isEqualTo(new MetricTypes.DiscardAck(true,"COMPLETE"));
        assertThat(discards.receive(discardRequest(summary))).isEqualTo(new MetricTypes.DiscardAck(true,"COMPLETE"));
        var conflict=new MetricTypes.LossSummary(spool,1,summary.points(),1,"CAPACITY_EXCEEDED",timestamp,timestamp,false,0);
        assertThatThrownBy(()->discards.receive(discardRequest(conflict))).isInstanceOf(io.lisops.foundation.http.ApiException.class);
        var incomplete=new MetricTypes.LossSummary(spool,2,List.of(),0,"SUMMARY_INCOMPLETE",timestamp,timestamp,true,3);
        assertThat(discards.receive(discardRequest(incomplete))).isEqualTo(new MetricTypes.DiscardAck(true,"UNKNOWN_LOSS"));
        assertThat(receipts.find(receipt.point().key()).getFirst().status()).isEqualTo("PENDING");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM metric_discard_summaries WHERE agent_id=?",Long.class,agent)).isEqualTo(2);
    }

    /** 不能用本探针未知 sampleId 冒认另一探针已知的点摘要。 */
    @Test void discardCannotClaimAnotherAgentsKnownPointHash() {
        var foreign=historical(receipts.databaseNow().minusSeconds(1),"PENDING",35);
        seedIdentity();
        long timestamp=foreign.point().collectedAt();
        var summary=new MetricTypes.LossSummary(UUID.randomUUID(),1,
                List.of(new MetricTypes.LostPoint(UUID.randomUUID(),foreign.point().key())),1,"TTL_EXPIRED",timestamp,timestamp,false,0);
        assertThatThrownBy(()->discards.receive(discardRequest(summary))).isInstanceOf(io.lisops.foundation.http.ApiException.class);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM metric_discard_summaries WHERE agent_id=?",Long.class,agent)).isZero();
    }

    /** 显式登记冻结 root 映射，重放允许、设备变更和测试根卷拒绝。 */
    @Test void finiteRegistrationRejectsMappingChangeAndTestRoot() {
        var registration=new MetricRegistrationTypes.Register(agent,"mount","root","/","8:1",null);
        assertThat(registry.register(host,registration)).isEqualTo(registry.register(host,registration));
        assertThatThrownBy(()->registry.register(host,new MetricRegistrationTypes.Register(agent,"mount","root","/","8:2",null)))
                .isInstanceOf(io.lisops.foundation.http.ApiException.class);
        assertThatThrownBy(()->registry.register(host,new MetricRegistrationTypes.Register(agent,"mount","ops_test","/","8:1",268435456L)))
                .isInstanceOf(io.lisops.foundation.http.ApiException.class);
        assertThat(registry.budget(host,agent).perAgentSeries()).isEqualTo(5);
    }

    /**
     * 隔离 fixture 可合成历史接收时刻，不经过任何生产回填入口。
     * @param first 明确标识为合成的历史接收时间
     * @param status 初始生产状态
     * @param measurement 仅用于 VM 和摘要的测试值，不写入 PG
     * @return 无值生产元数据
     */
    private MetricReceiptRepository.Receipt historical(Instant first,String status,double measurement) {
        var canonical=MetricPointIdentity.series(host,agent,series);
        var point=MetricPointIdentity.point(canonical,first.minusSeconds(1).toEpochMilli());
        jdbc.update("INSERT INTO metric_series_registry(series_key,canonical_labels,host_id,agent_id,metric,retain_until) VALUES (?,?,?,?,?,?)",canonical.key(),canonical.labels(),host,agent,series.metric(),Timestamp.from(first.plusSeconds(605400)));
        jdbc.update("INSERT INTO metric_point_keys(point_key,series_key,canonical_labels,collected_at,content_hash,host_id,agent_id,recovery_generation,credential_version,first_received_at) VALUES (?,?,?,?,?,?,?,?,1,?)",
                point.key(),canonical.key(),point.labels(),point.collectedAt(),MetricPointIdentity.contentHash(point,measurement),host,agent,generation,Timestamp.from(first));
        Instant terminal=status.equals("PENDING") ? null : first.plusSeconds(1);
        jdbc.update("""
                INSERT INTO metric_receipts(point_key,first_received_at,first_sample_age_ms,quality,status,reason,storage_outcome,
                  retry_until,hard_deadline,protect_until,first_confirmed_at,terminal_at,next_check_at)
                VALUES (?,?,0,ARRAY['GOOD'],?,'FIXTURE','UNKNOWN',?,?,?, ?,?,?)
                """,point.key(),Timestamp.from(first),status,Timestamp.from(first.plusSeconds(600)),Timestamp.from(first.plusSeconds(900)),
                Timestamp.from(first.plusSeconds(605400)),terminal==null ? null : Timestamp.from(terminal),terminal==null ? null : Timestamp.from(terminal),Timestamp.from(first));
        return receipts.find(point.key()).getFirst();
    }

    /**
     * 创建固定 CPU 观测。
     * @param timestamp 真实采样毫秒
     * @param measurement 有限百分比
     * @return 外部协议采样
     */
    private MetricTypes.Sample sample(long timestamp,double measurement) {
        return new MetricTypes.Sample(UUID.randomUUID(),series.metric(),Map.of(),timestamp,measurement,1000,MetricTypes.Availability.AVAILABLE,null);
    }

    /**
     * 提供测试身份当前连接栅栏，身份本体仍由真实 PG 核验。
     * @param sample 本次单个观测
     * @return 可信机器转交 fixture
     */
    private MetricTypes.Ingest request(MetricTypes.Sample sample) { return new MetricTypes.Ingest(host,agent,1,"fixture-gateway","fixture-connection",1,generation,List.of(sample)); }

    /**
     * 创建与指标上传相同身份栅栏的摘要请求。
     * @param summary 真实待验证的无值摘要
     * @return 独立摘要接收请求
     */
    private MetricTypes.DiscardIngest discardRequest(MetricTypes.LossSummary summary) {
        return new MetricTypes.DiscardIngest(host,agent,1,"fixture-gateway","fixture-connection",1,generation,summary);
    }

    /**
     * VM 导入异步可见期间只能 RETRY；有界真实重传后仍要求持久确认才算成功。
     * @param sample 保持采样身份及内容不变的真实输入
     * @return 最后一次生产接收回执
     * @throws InterruptedException 等待异步导入期间被测试运行器中断
     */
    private MetricTypes.PointAck awaitStored(MetricTypes.Sample sample) throws InterruptedException {
        long deadline=System.nanoTime()+Duration.ofSeconds(12).toNanos();
        MetricTypes.PointAck acknowledgement=ingestion.ingest(request(sample)).points().getFirst();
        while (acknowledgement.status()==MetricTypes.AckStatus.RETRY && System.nanoTime()<deadline) {
            Thread.sleep(200);
            acknowledgement=ingestion.ingest(request(sample)).points().getFirst();
        }
        return acknowledgement;
    }

    /**
     * 只读重试真实 VM 原点，禁止用测试替身伪造写入结果。
     * @param receipt 真实数据库预留记录
     * @return 最后一次有界原点核验
     * @throws Exception VM 原点查询或测试等待失败
     */
    private MetricOriginVerifier.Outcome awaitOrigin(MetricReceiptRepository.Receipt receipt) throws Exception {
        long deadline=System.nanoTime()+Duration.ofSeconds(12).toNanos();
        MetricOriginVerifier.Outcome outcome=origins.verify(receipt);
        while (outcome==MetricOriginVerifier.Outcome.ABSENT_AT_CHECK && System.nanoTime()<deadline) {
            Thread.sleep(200);
            outcome=origins.verify(receipt);
        }
        return outcome;
    }

    /** 只清理本例随机创建的 schema，保留独立 PG/VM 开发环境供其他模块自检。 */
    @AfterAll void cleanup() {
        if (vm!=null) vm.close();
        if (source!=null) source.close();
        if (admin!=null) admin.execute("DROP SCHEMA "+schema+" CASCADE");
    }
}
