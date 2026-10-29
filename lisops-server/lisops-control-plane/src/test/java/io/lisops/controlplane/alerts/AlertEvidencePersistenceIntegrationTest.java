package io.lisops.controlplane.alerts;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import io.lisops.contracts.EntityId;
import io.lisops.controlplane.alerts.dto.AlertPublishCoordinates;
import io.lisops.controlplane.alerts.dto.AlertPublishLease;
import io.lisops.controlplane.alerts.dto.AlertTypes;
import io.lisops.controlplane.alerts.integration.AlertBroker;
import io.lisops.controlplane.alerts.integration.AlertNotificationConsumer;
import io.lisops.controlplane.alerts.mapper.AlertDeliveryMapper;
import io.lisops.controlplane.alerts.mapper.AlertNotificationMapper;
import io.lisops.controlplane.alerts.mapper.AlertOutboxMapper;
import io.lisops.controlplane.alerts.mapper.AlertQueryMapper;
import io.lisops.controlplane.alerts.mapper.AlertRuleMapper;
import io.lisops.controlplane.alerts.mapper.AlertStateMapper;
import io.lisops.controlplane.alerts.repository.AlertDeliveryRepository;
import io.lisops.controlplane.alerts.repository.AlertNotificationRepository;
import io.lisops.controlplane.alerts.repository.AlertOutboxRepository;
import io.lisops.controlplane.alerts.repository.AlertRuleRepository;
import io.lisops.controlplane.alerts.repository.AlertStateRepository;
import io.lisops.controlplane.alerts.service.impl.AlertDeliveryServiceImpl;
import io.lisops.controlplane.alerts.service.impl.AlertQueryServiceImpl;
import io.lisops.controlplane.alerts.validation.ThresholdWindow;
import io.lisops.controlplane.audit.dto.AuditQuery;
import io.lisops.controlplane.audit.dto.AuditTypes;
import io.lisops.controlplane.audit.mapper.AuditMapper;
import io.lisops.controlplane.audit.repository.AuditRepository;
import io.lisops.controlplane.audit.service.AuditWriter;
import io.lisops.controlplane.audit.service.HostOperationChangeWriter;
import io.lisops.controlplane.audit.service.impl.AuditQueryServiceImpl;
import io.lisops.controlplane.audit.service.impl.AuditWriterImpl;
import io.lisops.controlplane.audit.service.impl.HostOperationChangeWriterImpl;
import io.lisops.controlplane.evidence.dto.EvidenceTypes;
import io.lisops.controlplane.evidence.dto.StoredEvidence;
import io.lisops.controlplane.evidence.mapper.EvidenceAuthorizationMapper;
import io.lisops.controlplane.evidence.mapper.EvidenceMapper;
import io.lisops.controlplane.evidence.repository.EvidenceRepository;
import io.lisops.controlplane.evidence.service.impl.EvidenceRequestAuthorizer;
import io.lisops.controlplane.identity.dto.IdentityDtos;
import io.lisops.controlplane.identity.service.SecurityAccess;
import io.lisops.controlplane.support.MybatisPersistenceTestSupport;
import io.lisops.foundation.http.ApiException;
import io.lisops.foundation.persistence.id.SnowflakeIds;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.TransactionTemplate;
import static io.lisops.controlplane.support.TestEntityIds.nextId;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 真实PG隔离schema验证事务、attempt fence、inbox、TTL和双维配额；VM/MQ/MinIO不在本类范围。 */
@EnabledIfEnvironmentVariable(named="LISOPS_TEST_DB_URL",matches=".+")
class AlertEvidencePersistenceIntegrationTest {
    private final EntityId user=nextId(),host=nextId(),agent=nextId();
    private final String generation="g".repeat(43),schema="p05_alerts_"+UUID.randomUUID().toString().replace("-","");
    private final Instant now=Instant.now().truncatedTo(ChronoUnit.MICROS);
    private final ObjectMapper json=new ObjectMapper().registerModule(new io.lisops.foundation.http.EntityIdJsonModule()).findAndRegisterModules().disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    private JdbcTemplate jdbc;
    private SqlSessionTemplate mappings;
    private TransactionTemplate transactions;
    private AlertRuleRepository rules;
    private AlertStateRepository states;
    private Clock clock;
    private SnowflakeIds ids;
    private SecurityAccess access;

    /**
     * 创建随机schema并执行全部正式迁移，全部种子明确为测试数据。
     *
     * @throws Exception 解析正式持久化映射或初始化隔离测试数据失败
     */
    @BeforeEach void setUp() throws Exception {
        String url=required("LISOPS_TEST_DB_URL"),username=required("LISOPS_TEST_DB_MIGRATION_USERNAME"),password=required("LISOPS_TEST_DB_MIGRATION_PASSWORD");
        Flyway.configure().dataSource(url,username,password).schemas(schema).defaultSchema(schema).load().migrate();
        var source=new DriverManagerDataSource(url+(url.contains("?")?"&":"?")+"currentSchema="+schema,username,password);
        jdbc=MybatisPersistenceTestSupport.jdbc(source); transactions=new TransactionTemplate(new DataSourceTransactionManager(source));
        mappings=MybatisPersistenceTestSupport.sqlSession(source);
        ids=new SnowflakeIds(source);
        clock=Clock.fixed(now,ZoneOffset.UTC); rules=new AlertRuleRepository(mapper(AlertRuleMapper.class),json,ids); states=new AlertStateRepository(mapper(AlertStateMapper.class),json,ids);
        access=mock(SecurityAccess.class); when(access.current()).thenReturn(new IdentityDtos.Principal(user,"synthetic-user",Set.of("evidence:read"),generation));
        seed();
    }
    /** 只删除本测试自己生成的随机schema。 */
    @AfterEach void tearDown() { if (ids!=null) ids.close(); if (jdbc!=null) jdbc.execute("DROP SCHEMA "+schema+" CASCADE"); }
    /** 状态与outbox同事务回滚；生命周期及inbox反复消费只产生一份逻辑通知。 */
    @Test void lifecycleOutboxAndInboxRemainAtomicAndIdempotent() {
        var rule=createRule();
        assertThatThrownBy(()->transactions.executeWithoutResult(status->{ states.trigger(rule,AlertTypes.Kind.THRESHOLD,now); throw new IllegalStateException("synthetic rollback"); })).isInstanceOf(IllegalStateException.class);
        assertThat(count("alerts")).isZero(); assertThat(count("alert_outbox")).isZero();
        EntityId alert=transactions.execute(status->states.trigger(rule,AlertTypes.Kind.THRESHOLD,now));
        for (int repeat=0;repeat<3;repeat++) transactions.executeWithoutResult(status->states.recover(alert,host,now.plusSeconds(120)));
        assertThat(count("alert_events")).isEqualTo(2); assertThat(count("alert_outbox")).isEqualTo(2);
        var consumer=notificationConsumer();
        for (EntityId event:jdbc.query("SELECT id FROM alert_events",(row,index)->new EntityId(row.getLong(1)))) for(int repeat=0;repeat<3;repeat++)
            transactions.executeWithoutResult(status->ReflectionTestUtils.invokeMethod(consumer,"notifyEvent",event));
        assertThat(count("alert_consumer_inbox")).isEqualTo(2); assertThat(count("alert_notifications")).isEqualTo(2);
    }
    /** 同attempt return+ACK保留待发，旧attempt迟到ACK不能覆盖新租约。 */
    @Test void returnedAckAndStaleAttemptNeverMarkPublished() {
        var rule=createRule(); transactions.executeWithoutResult(status->states.trigger(rule,AlertTypes.Kind.THRESHOLD,now));
        var outbox=new AlertOutboxRepository(mapper(AlertOutboxMapper.class),clock,ids);
        var first=transactions.execute(status->outbox.claim()); transactions.executeWithoutResult(status->outbox.started(first,new AlertPublishCoordinates(UUID.randomUUID(),1)));
        transactions.executeWithoutResult(status->outbox.completed(first,new AlertBroker.Outcome(false,true,true,"UNROUTABLE")));
        assertThat(jdbc.queryForObject("SELECT published_at IS NULL FROM alert_outbox",Boolean.class)).isTrue();
        jdbc.update("UPDATE alert_outbox SET next_attempt_at=CURRENT_TIMESTAMP-interval '1 second'");
        var second=transactions.execute(status->outbox.claim()); assertThat(second.eventId()).isEqualTo(first.eventId()); assertThat(second.attemptId()).isNotEqualTo(first.attemptId());
        transactions.executeWithoutResult(status->outbox.completed(first,new AlertBroker.Outcome(true,false,true,"ACK_ROUTED")));
        assertThat(jdbc.queryForObject("SELECT published_at IS NULL FROM alert_outbox",Boolean.class)).isTrue();
        transactions.executeWithoutResult(status->{ outbox.started(second,new AlertPublishCoordinates(UUID.randomUUID(),1)); outbox.completed(second,new AlertBroker.Outcome(true,false,true,"ACK_ROUTED")); });
        assertThat(jdbc.queryForObject("SELECT published_at IS NOT NULL FROM alert_outbox",Boolean.class)).isTrue();
    }
    /** RESERVED不对外可读，恰好七天即拒读；清理失败保留DELETING意图。 */
    @Test void evidenceVisibilityExpiryAndCleanupRetryAreEnforced() {
        var repository=new EvidenceRepository(mapper(EvidenceMapper.class),json,clock,ids); EntityId id=nextId();
        var metadata=metadata(id,now); var authorization=new EvidenceTypes.Authorization(user,host,"evidence:read",generation,0,"evidence-v1");
        transactions.executeWithoutResult(status->repository.reserve(new StoredEvidence(metadata,"evidence/"+id+".json"),authorization));
        assertThatThrownBy(()->repository.find(id)).isInstanceOf(ApiException.class);
        transactions.executeWithoutResult(status->repository.ready(id)); assertThat(repository.find(id).metadata().sha256()).isEqualTo("0".repeat(64));
        var expired=new EvidenceRepository(mapper(EvidenceMapper.class),json,Clock.fixed(now.plusSeconds(604800),ZoneOffset.UTC),ids);
        assertThatThrownBy(()->expired.find(id)).isInstanceOf(ApiException.class);
        EntityId orphan=nextId(); transactions.executeWithoutResult(status->repository.reserve(new StoredEvidence(metadata(orphan,now.minusSeconds(604800)),"evidence/"+orphan+".json"),authorization));
        var cleanup=transactions.execute(status->repository.claimCleanup()); assertThat(cleanup.metadata().evidenceId()).isEqualTo(orphan);
        transactions.executeWithoutResult(status->repository.cleanupFailed(orphan));
        assertThat(jdbc.queryForObject("SELECT status FROM diagnostic_evidence WHERE id=?",String.class,orphan)).isEqualTo("DELETING");
        assertThat(jdbc.queryForObject("SELECT cleanup_reason FROM diagnostic_evidence WHERE id=?",String.class,orphan)).isEqualTo("OBJECT_DELETE_FAILED");
    }
    /** 逻辑外键在真实写入事务核对用户、授权主机与探针归属，缺失关系不能留下预留。 */
    @Test void evidenceReservationRejectsMissingOrMismatchedParents() {
        var repository=new EvidenceRepository(mapper(EvidenceMapper.class),json,clock,ids);
        EntityId id=nextId();
        var stored=new StoredEvidence(metadata(id,now),"evidence/"+id+".json");
        for (var authorization:new EvidenceTypes.Authorization[]{
                new EvidenceTypes.Authorization(nextId(),host,"evidence:read",generation,0,"evidence-v1"),
                new EvidenceTypes.Authorization(user,nextId(),"evidence:read",generation,0,"evidence-v1")}) {
            assertThatThrownBy(()->transactions.executeWithoutResult(status->repository.reserve(stored,authorization)))
                    .isInstanceOf(ApiException.class);
        }
        jdbc.update("UPDATE agents SET host_id=? WHERE id=?",nextId(),agent);
        var authorization=new EvidenceTypes.Authorization(user,host,"evidence:read",generation,0,"evidence-v1");
        assertThatThrownBy(()->transactions.executeWithoutResult(status->repository.reserve(stored,authorization)))
                .isInstanceOf(ApiException.class);
        assertThat(count("diagnostic_evidence")).isZero();
        EntityId platformId=nextId();
        var platformMetadata=new EvidenceTypes.Metadata(platformId,host,null,0,UUID.randomUUID(),EvidenceTypes.Type.HOST_SUMMARY,
                "platform-host","0".repeat(64),2,now,now,now.plusSeconds(604800),null,null,false,Set.of("GOOD"));
        transactions.executeWithoutResult(status->repository.reserve(new StoredEvidence(platformMetadata,"evidence/"+platformId+".json"),authorization));
        transactions.executeWithoutResult(status->repository.ready(platformId));
        assertThat(repository.find(platformId).metadata().agentId()).isNull();
        assertThat(count("diagnostic_evidence")).isEqualTo(1);
    }

    /** 同用户/主机第二个在途拒绝，释放后第七次滚动分钟请求仍拒绝。 */
    @Test void quotaUsesPersistentInflightAndRollingMinute() {
        var authorizer=new EvidenceRequestAuthorizer(mapper(EvidenceAuthorizationMapper.class),access,clock,ids);
        var collection=new EvidenceTypes.Collect(EvidenceTypes.Type.PROCESS_SNAPSHOT,null,null,null,10,500);
        var first=transactions.execute(status->authorizer.authorize(host,collection));
        assertThatThrownBy(()->transactions.execute(status->authorizer.authorize(host,collection))).isInstanceOf(ApiException.class);
        transactions.executeWithoutResult(status->authorizer.release(first));
        for(int index=1;index<6;index++) {
            var request=transactions.execute(status->authorizer.authorize(host,collection)); transactions.executeWithoutResult(status->authorizer.release(request));
        }
        assertThatThrownBy(()->transactions.execute(status->authorizer.authorize(host,collection))).isInstanceOf(ApiException.class);
        assertThat(count("evidence_request_history")).isEqualTo(6);
        assertThat(jdbc.queryForObject("SELECT bool_and(id>9007199254740991) FROM evidence_request_history",Boolean.class)).isTrue();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM evidence_request_history WHERE correlation_id=?",Long.class,first.correlationId())).isEqualTo(1);
    }
    /** 真正Spring事务代理下拒绝/失败独立提交，外层业务回滚不会删除失败来源。 */
    @Test void failureChangeSurvivesOuterRollbackThroughTransactionProxy() {
        var writer=new HostOperationChangeWriterImpl(new AuditRepository(mapper(AuditMapper.class)),json,access,new AuditWriterImpl(new AuditRepository(mapper(AuditMapper.class)),clock,ids),ids);
        var factory=new ProxyFactory(writer);
        factory.addAdvice(new TransactionInterceptor(transactions.getTransactionManager(),new AnnotationTransactionAttributeSource()));
        var transactional=(HostOperationChangeWriter)factory.getProxy();
        assertThatThrownBy(()->transactions.executeWithoutResult(status->{
            transactional.failed(new AuditTypes.FailedChange(user,host,"host:update","DENIED"));
            transactional.failed(new AuditTypes.FailedChange(user,host,"alert-rule:update","FAILURE"));
            throw new IllegalStateException("synthetic outer rollback");
        })).isInstanceOf(IllegalStateException.class);
        assertThat(jdbc.queryForList("SELECT outcome FROM host_operation_changes ORDER BY outcome",String.class)).containsExactly("DENIED","FAILURE");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM host_operation_changes WHERE actor_id=? AND host_id=? AND occurred_at IS NOT NULL AND received_at IS NOT NULL AND safe_fields='{}'::jsonb",Long.class,user,host)).isEqualTo(2);
    }
    /** 八次耗尽后保留历史与eventId，人工恢复只增加新预算且审计同事务。 */
    @Test void manualRetryPreservesOriginalEventAndAttemptHistory() {
        var rule=createRule(); EntityId alert=transactions.execute(status->states.trigger(rule,AlertTypes.Kind.THRESHOLD,now));
        var outbox=new AlertOutboxRepository(mapper(AlertOutboxMapper.class),clock,ids); EntityId event=jdbc.queryForObject("SELECT event_id FROM alert_outbox",(row,index)->new EntityId(row.getLong(1)));
        for(int index=0;index<8;index++) {
            jdbc.update("UPDATE alert_outbox SET next_attempt_at=CURRENT_TIMESTAMP-interval '1 second'");
            var pending=transactions.execute(status->outbox.claim());
            transactions.executeWithoutResult(status->{ outbox.started(pending,new AlertPublishCoordinates(UUID.randomUUID(),1)); outbox.completed(pending,new AlertBroker.Outcome(false,true,true,"UNROUTABLE")); });
        }
        assertThat(jdbc.queryForObject("SELECT manual_review FROM alert_outbox",Boolean.class)).isTrue();
        AlertPublishLease exhausted=transactions.execute(status->outbox.claim()); assertThat(exhausted).isNull();
        var delivery=new AlertDeliveryServiceImpl(new AlertDeliveryRepository(mapper(AlertDeliveryMapper.class)),access,new AuditWriterImpl(new AuditRepository(mapper(AuditMapper.class)),clock,ids));
        var retry=transactions.execute(status->delivery.retry(alert)); assertThat(retry.publishEvents()).isEqualTo(1); assertThat(retry.consumeEvents()).isZero();
        var next=transactions.execute(status->outbox.claim()); assertThat(next.eventId()).isEqualTo(event); assertThat(next.attemptNo()).isEqualTo(9);
        transactions.executeWithoutResult(status->{ outbox.started(next,new AlertPublishCoordinates(UUID.randomUUID(),1)); outbox.completed(next,new AlertBroker.Outcome(true,false,true,"ACK_ROUTED")); });
        assertThat(count("alert_publish_attempts")).isEqualTo(9); assertThat(count("audit_events")).isEqualTo(1);
        var audit=new AuditQueryServiceImpl(new AuditRepository(mapper(AuditMapper.class)));
        var page=transactions.execute(status->audit.list(new AuditQuery(1,10,null,"alert:delivery-retry","SUCCESS",user)));
        assertThat(page.total()).isEqualTo(1); assertThat(page.items()).hasSize(1);
        assertThat(page.items().getFirst().actorId()).isEqualTo(user.toString());
    }
    /** 消费重试领取前持久计数，连续崩溃最多五次后转人工且不会无限重投。 */
    @Test void crashedConsumptionAttemptsExhaustPersistentBudget() {
        var rule=createRule(); EntityId alert=transactions.execute(status->states.trigger(rule,AlertTypes.Kind.THRESHOLD,now));
        EntityId event=jdbc.queryForObject("SELECT id FROM alert_events",(row,index)->new EntityId(row.getLong(1)));
        jdbc.update("INSERT INTO alert_consume_failures(event_id,attempts,next_attempt_at,reason) VALUES (?,1,CURRENT_TIMESTAMP,'SYNTHETIC_CRASH')",event);
        var notifications=new AlertNotificationRepository(mapper(AlertNotificationMapper.class),ids);
        for(int index=0;index<4;index++) {
            jdbc.update("UPDATE alert_consume_failures SET next_attempt_at=CURRENT_TIMESTAMP-interval '1 second'");
            EntityId claimed=transactions.execute(status->notifications.claimRetry()); assertThat(claimed).isEqualTo(event);
        }
        jdbc.update("UPDATE alert_consume_failures SET next_attempt_at=CURRENT_TIMESTAMP-interval '1 second'");
        EntityId exhausted=transactions.execute(status->notifications.claimRetry());
        assertThat(exhausted).isNull();
        assertThat(jdbc.queryForObject("SELECT manual_review FROM alert_consume_failures",Boolean.class)).isTrue();
        var delivery=new AlertDeliveryServiceImpl(new AlertDeliveryRepository(mapper(AlertDeliveryMapper.class)),access,new AuditWriterImpl(new AuditRepository(mapper(AuditMapper.class)),clock,ids));
        assertThat(transactions.execute(status->delivery.retry(alert)).consumeEvents()).isEqualTo(1);
    }
    /** 超过三十天的未决意图继续保存并阻断新事件接收。 */
    @Test void unresolvedBeyondThirtyDaysBlocksNewEventsWithoutDeletingIntent() {
        var rule=createRule(); EntityId alert=transactions.execute(status->states.trigger(rule,AlertTypes.Kind.THRESHOLD,now));
        jdbc.update("UPDATE alert_outbox SET created_at=CURRENT_TIMESTAMP-interval '30 days'");
        assertThatThrownBy(()->transactions.executeWithoutResult(status->states.recover(alert,host,now.plusSeconds(120))))
                .isInstanceOf(ApiException.class).extracting("code").isEqualTo("ALERT_DELIVERY_OVERDUE");
        assertThat(count("alert_outbox")).isEqualTo(1); assertThat(jdbc.queryForObject("SELECT status FROM alerts",String.class)).isEqualTo("FIRING");
    }
    /** 真实映射覆盖动态授权过滤、历史版本、窗口读写和通知分页，避免仅验证插入路径。 */
    @Test void mappedQueriesPreserveVersionsWindowsAndAuthorizationFilters() {
        var original=createRule();
        assertThat(rules.list(Set.of(host))).extracting(AlertTypes.Rule::id).containsExactly(original.id());
        assertThat(rules.list(Set.of())).isEmpty();
        assertThat(rules.enabled()).extracting(AlertTypes.Rule::id).containsExactly(original.id());
        var request=original.configuration();
        var replacement=new AlertTypes.RuleRequest(host,agent,"updated",request.metric(),Map.of(),request.triggerOperator(),85,
                request.recoveryOperator(),55,request.severity(),true,0);
        transactions.executeWithoutResult(status->rules.update(original.id(),replacement));
        var updated=rules.find(original.id());
        assertThat(updated.configuration().version()).isEqualTo(1);
        assertThat(rules.revision(original.id(),0).configuration().triggerThreshold()).isEqualTo(80);
        transactions.executeWithoutResult(status->{
            var state=states.lock(original.id()); states.fence(state,1); state.watermark=12345;
            state.trigger=new ThresholdWindow(1000,3); states.save(original.id(),state);
        });
        var persisted=transactions.execute(status->states.lock(original.id()));
        assertThat(persisted.ruleVersion).isEqualTo(1); assertThat(persisted.watermark).isEqualTo(12345);
        assertThat(persisted.trigger).isEqualTo(new ThresholdWindow(1000,3));
        EntityId alert=transactions.execute(status->states.trigger(updated,AlertTypes.Kind.THRESHOLD,now));
        when(access.visibleHostIds()).thenReturn(Set.of(host));
        var queries=new AlertQueryServiceImpl(mapper(AlertQueryMapper.class),access,mock(AuditWriter.class),clock);
        assertThat(queries.page(new AlertTypes.Filter(null,AlertTypes.Status.FIRING,1,10)).total()).isEqualTo(1);
        assertThat(queries.page(new AlertTypes.Filter(null,AlertTypes.Status.RESOLVED,1,10)).items()).isEmpty();
        var acknowledged=transactions.execute(status->queries.acknowledge(alert));
        assertThat(acknowledged.status()).isEqualTo(AlertTypes.Status.ACKNOWLEDGED);
        assertThat(acknowledged.acknowledgedBy()).isEqualTo(user);
        EntityId event=jdbc.queryForObject("SELECT id FROM alert_events WHERE alert_id=?",(row,index)->new EntityId(row.getLong(1)),alert);
        var notifications=new AlertNotificationRepository(mapper(AlertNotificationMapper.class),ids);
        transactions.executeWithoutResult(status->notifications.notifyEvent(event));
        assertThat(queries.notifications(1,10).items()).extracting(AlertTypes.Notification::eventId).containsExactly(event);
        assertThat(queries.notifications(1,10).total()).isEqualTo(1);
        transactions.executeWithoutResult(status->rules.delete(original.id(),1));
        assertThat(rules.enabled()).isEmpty();
        assertThat(rules.revision(original.id(),1).configuration().name()).isEqualTo("updated");
    }
    /**
     * 注册本测试实际调用的生产映射，继续使用同一数据源事务。
     * @param <T> 映射合同类型
     * @param type 生产映射接口
     * @return 真实 SQL 代理
     */
    private <T> T mapper(Class<T> type) {
        if (!mappings.getConfiguration().hasMapper(type)) mappings.getConfiguration().addMapper(type);
        return mappings.getMapper(type);
    }
    /**
     * 构造只核验数据库路径的消费者，消息容器保持未启动。
     * @return 连接真实通知仓储的消费者
     */
    private AlertNotificationConsumer notificationConsumer() {
        var broker=mock(AlertBroker.class);
        when(broker.queue()).thenReturn("synthetic-notifications");
        return new AlertNotificationConsumer(broker,new AlertNotificationRepository(mapper(AlertNotificationMapper.class),ids),
                json,transactions.getTransactionManager(),mock(ConnectionFactory.class));
    }
    /**
     * 构造真实数据库规则，无指标值副本。
     * @return 刚提交的规则
     */
    private AlertTypes.Rule createRule() {
        EntityId id=nextId(); var request=new AlertTypes.RuleRequest(host,agent,"synthetic-cpu","lisops_host_cpu_utilization_percent_v1",Map.of(),AlertTypes.Operator.GT,80,
                AlertTypes.Operator.LT,60,AlertTypes.Severity.WARNING,true,0);
        transactions.executeWithoutResult(status->rules.insert(id,request)); return rules.find(id);
    }
    /**
     * 构造保留边界元数据，正文对象不在本PG测试中伪造为已上传。
     * @param id 证据标识
     * @param receivedAt 接收时间
     * @return 合成元数据
     */
    private EvidenceTypes.Metadata metadata(EntityId id,Instant receivedAt) { return new EvidenceTypes.Metadata(id,host,agent,1,UUID.randomUUID(),EvidenceTypes.Type.PROCESS_SNAPSHOT,"os-process","0".repeat(64),2,
            receivedAt,receivedAt,receivedAt.plusSeconds(604800),null,null,false,Set.of("GOOD")); }
    /**
     * 读取固定测试表计数，不接收外部表名。
     * @param table 当前测试硬编码表名
     * @return 行数
     */
    private long count(String table) { return jdbc.queryForObject("SELECT count(*) FROM "+table,Long.class); }
    /** 构造资产、注册绑定及可接收站内通知的授权用户。 */
    private void seed() {
        jdbc.update("INSERT INTO iam_users(id,username,password_hash,recovery_generation) VALUES (?,'synthetic-user','$argon2id$v=19$synthetic',?)",user,generation);
        jdbc.update("INSERT INTO iam_user_roles(user_id,role_id) SELECT ?,id FROM iam_roles WHERE code='VIEWER'",user);
        jdbc.update("INSERT INTO hosts(id,identifier,name,address,platform) VALUES (?,'synthetic-host','Synthetic Host','192.0.2.1','LINUX')",host);
        jdbc.update("INSERT INTO host_grants(id,host_id,user_id,recovery_generation,created_by) VALUES (?,?,?,?,?)",nextId(),host,user,generation,user);
        EntityId credential=nextId(),binding=nextId();
        jdbc.update("INSERT INTO registration_credentials(id,host_id,secret_digest,recovery_generation,issued_by,issued_at,expires_at) VALUES (?,?,?,?,?,?,?)",credential,host,"0".repeat(64),generation,user,Timestamp.from(now),Timestamp.from(now.plusSeconds(600)));
        jdbc.update("INSERT INTO registration_bindings(id,credential_id,host_id,recovery_generation,bound_at) VALUES (?,?,?,?,?)",binding,credential,host,generation,Timestamp.from(now));
        jdbc.update("INSERT INTO agents(id,host_id,binding_id,name,platform,secret_digest,recovery_generation,status,connection_epoch) VALUES (?,?,?,'synthetic-agent','LINUX',?,?,'ONLINE',1)",agent,host,binding,"0".repeat(64),generation);
    }
    /**
     * 只从进程环境读取隔离测试身份，禁止输出缺失值或凭据。
     * @param name 固定环境变量
     * @return 非空配置
     */
    private static String required(String name) { String setting=System.getenv(name); if(setting==null || setting.isBlank()) throw new IllegalStateException("Missing test configuration: "+name); return setting; }
}
