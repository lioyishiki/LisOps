package io.lisops.controlplane.metrics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.lisops.controlplane.agents.AgentRouteVerifier;
import io.lisops.controlplane.audit.HostOperationChangeWriter;
import io.lisops.foundation.integration.DependencyProperties;
import io.lisops.foundation.metrics.MetricTypes;
import io.lisops.foundation.security.TrustedRecovery;
import java.net.URI;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

/** 使用显式隔离 PG schema 和真实 VM 做开发自检，不证明长期容量或阶段验收。 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIfEnvironmentVariable(named="LISOPS_METRICS_TEST_JDBC_URL",matches="jdbc:postgresql:.*")
class MetricLedgerIntegrationTest {
    private final String schema="lisops_metrics_test_"+UUID.randomUUID().toString().replace("-","");
    private final String generation="a".repeat(43);
    private final MetricTypes.Series series=new MetricTypes.Series("lisops_host_cpu_utilization_percent_v1",Map.of());
    private JdbcTemplate admin;
    private JdbcTemplate jdbc;
    private MetricReceiptRepository receipts;
    private MetricDimensionRegistry registry;
    private MetricIdentityGuard identities;
    private VmMetricsClient vm;
    private MetricOriginVerifier origins;
    private MetricIngestionService ingestion;
    private MetricDiscardService discards;
    private UUID host;
    private UUID agent;
    private UUID binding;

    /** 在随机独立 schema 中只应用正式 V1–V4，网络地址与凭据仅从显式测试环境注入。 */
    @BeforeAll void initialize() {
        String url=System.getenv("LISOPS_METRICS_TEST_JDBC_URL");
        String username=System.getenv("LISOPS_METRICS_TEST_USER"); String password=System.getenv("LISOPS_METRICS_TEST_PASSWORD");
        admin=new JdbcTemplate(new DriverManagerDataSource(url,username,password));
        admin.execute("CREATE SCHEMA "+schema);
        DriverManagerDataSource source=new DriverManagerDataSource(url+(url.contains("?") ? "&" : "?")+"currentSchema="+schema,username,password);
        Flyway.configure().dataSource(source).schemas(schema).locations("classpath:db/migration").target(MigrationVersion.fromVersion("4")).load().migrate();
        jdbc=new JdbcTemplate(source);
        var recovery=mock(TrustedRecovery.class); when(recovery.current()).thenReturn(new TrustedRecovery.Current(generation,1));
        var routes=mock(AgentRouteVerifier.class); when(routes.current(any())).thenReturn(true);
        identities=new MetricIdentityGuard(jdbc,recovery,routes);
        var transactions=new TransactionTemplate(new DataSourceTransactionManager(source));
        registry=new MetricDimensionRegistry(jdbc,transactions,identities,mock(HostOperationChangeWriter.class));
        receipts=new MetricReceiptRepository(jdbc,transactions,registry,identities);
        var dependencies=new DependencyProperties(null,null,null,null,new DependencyProperties.Metrics(URI.create(System.getenv("LISOPS_METRICS_TEST_VM_ENDPOINT")),Duration.ofSeconds(2)),null);
        vm=new VmMetricsClient(dependencies,new ObjectMapper()); origins=new MetricOriginVerifier(vm);
        ingestion=new MetricIngestionService(identities,receipts,vm,origins);
        discards=new MetricDiscardService(jdbc,transactions,identities,new ObjectMapper());
    }

    /** 每例使用不同真实数据库身份；签名清单和 Redis 路由仅作为明确的外部权威 fixture。 */
    @BeforeEach void seedIdentity() {
        host=UUID.randomUUID(); agent=UUID.randomUUID(); binding=UUID.randomUUID();
        UUID actor=UUID.randomUUID(); UUID credential=UUID.randomUUID();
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

    /** 真实写入和原点确认后才成功，同点换 sampleId 不产生第二个逻辑点。 */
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

    /** 原 payload 已不可重传时仍可只读确认已经写入的原点，不重新写入。 */
    @Test void readonlyReconciliationAfterRetryWindow() throws Exception {
        Instant first=receipts.databaseNow().minusSeconds(720);
        var receipt=historical(first,"PENDING",30);
        vm.write(receipt.point(),30);
        assertThat(awaitOrigin(receipt)).isEqualTo(MetricOriginVerifier.Outcome.MATCH);
        assertThat(receipts.confirm(receipt)).isTrue();
        var confirmed=receipts.find(receipt.point().key()).getFirst();
        assertThat(confirmed.status()).isEqualTo("CONFIRMED");
        assertThat(confirmed.firstReceivedAt()).isEqualTo(first);
        var point=new MetricQueryService.ConfirmedPoint(series,receipt.point().collectedAt(),30,first,0,confirmed.firstConfirmedAt(),confirmed.quality());
        assertThat(point.realtimeEligible()).isFalse();
    }

    /** 读回早于到期、确认提交晚于到期时，只能持久拒绝，终态不能复活。 */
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

    /** 轮换后的旧凭据预留不能被后台确认，VM 中残留点也不能成为查询值。 */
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
        assertThat(receipts.cleanupBatch()).isGreaterThanOrEqualTo(1);
        assertThat(receipts.find(receipt.point().key())).isEmpty();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM metric_terminal_audits WHERE agent_id=?",Long.class,agent)).isEqualTo(1);
        assertThatThrownBy(()->MetricReceiptRepository.validateTimestamp(receipt.point().collectedAt(),receipts.databaseNow())).isInstanceOf(io.lisops.foundation.http.ApiException.class);
    }

    /** 不可用原因有持久来源且不创建值点，恢复确认后不再显示旧原因。 */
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
        var registration=new MetricDimensionRegistry.Register(agent,"mount","root","/","8:1",null);
        assertThat(registry.register(host,registration)).isEqualTo(registry.register(host,registration));
        assertThatThrownBy(()->registry.register(host,new MetricDimensionRegistry.Register(agent,"mount","root","/","8:2",null)))
                .isInstanceOf(io.lisops.foundation.http.ApiException.class);
        assertThatThrownBy(()->registry.register(host,new MetricDimensionRegistry.Register(agent,"mount","ops_test","/","8:1",268435456L)))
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
        if (admin!=null) admin.execute("DROP SCHEMA "+schema+" CASCADE");
    }
}
