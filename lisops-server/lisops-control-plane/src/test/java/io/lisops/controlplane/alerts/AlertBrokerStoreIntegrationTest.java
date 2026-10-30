package io.lisops.controlplane.alerts;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.rabbitmq.client.Channel;
import io.lisops.controlplane.alerts.dto.AlertPublishLease;
import io.lisops.controlplane.alerts.integration.AlertBroker;
import io.lisops.controlplane.evidence.integration.EvidenceObjectStore;
import io.lisops.controlplane.infrastructure.storage.ObjectStorageConfiguration;
import io.lisops.foundation.config.RuntimeProperties;
import io.lisops.foundation.integration.DependencyProperties;
import io.lisops.foundation.integration.RabbitInfrastructureConfiguration;
import io.minio.BucketExistsArgs;
import io.minio.DeleteBucketPolicyArgs;
import io.minio.MinioClient;
import io.minio.SetBucketPolicyArgs;
import io.minio.errors.ErrorResponseException;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.boot.autoconfigure.amqp.RabbitAutoConfiguration;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.util.TestPropertyValues;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import static io.lisops.controlplane.support.TestEntityIds.nextId;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 隔离真实RabbitMQ/MinIO短测，不启动平台或替代完整故障、容量与端到端验收。 */
@EnabledIfEnvironmentVariable(named="LISOPS_TEST_ALERT_MQ_PORT",matches=".+")
class AlertBrokerStoreIntegrationTest {
    private AlertBroker broker;
    private CachingConnectionFactory messageFactory;
    private AnnotationConfigApplicationContext messageContext;
    private EvidenceObjectStore objects;
    private MinioClient minio;
    private String storeEndpoint;
    private final String objectKey="evidence/synthetic-"+UUID.randomUUID()+".json";

    /** 只从进程读取隔离依赖身份，禁止把秘密拼入命令或报告。 */
    @BeforeEach void setUp() {
        var runtime=mock(RuntimeProperties.class); when(runtime.environment()).thenReturn("local");
        var dependencies=mock(DependencyProperties.class);
        when(dependencies.broker()).thenReturn(new DependencyProperties.Broker("127.0.0.1",Integer.parseInt(required("LISOPS_TEST_ALERT_MQ_PORT")),
                required("LISOPS_TEST_ALERT_MQ_USERNAME"),required("LISOPS_TEST_ALERT_MQ_PASSWORD"),"/",Duration.ofSeconds(2)));
        storeEndpoint="http://127.0.0.1:"+required("LISOPS_TEST_EVIDENCE_STORE_PORT");
        when(dependencies.store()).thenReturn(new DependencyProperties.Store(URI.create(storeEndpoint),required("LISOPS_TEST_EVIDENCE_STORE_ACCESS_KEY"),
                required("LISOPS_TEST_EVIDENCE_STORE_SECRET_KEY"),Duration.ofSeconds(2)));
        initializeBroker(dependencies);
        var template=messageContext.getBean(RabbitTemplate.class);
        var admin=new RabbitAdmin(messageFactory);
        String queue="lisops.local.alerts";
        admin.declareExchange(new DirectExchange(queue,true,false));
        admin.declareQueue(new Queue(queue,true,false,false));
        admin.declareBinding(new Binding(queue,Binding.DestinationType.QUEUE,queue,"alert",java.util.Map.of()));
        broker=new AlertBroker(runtime,dependencies,new ObjectMapper().registerModule(new io.lisops.foundation.http.EntityIdJsonModule()),template,"http://127.0.0.1:"+required("LISOPS_TEST_ALERT_MQ_MANAGEMENT_PORT"));
        minio=new ObjectStorageConfiguration(dependencies).minioClient(dependencies);
        objects=new EvidenceObjectStore(runtime,minio);
    }

    /**
     * 只清理本测试的对象和私有策略夹具，保留共享容器由创建者统一关闭。
     * @throws Exception 清理依赖异常
     */
    @AfterEach void tearDown() throws Exception {
        if (minio!=null && minio.bucketExists(BucketExistsArgs.builder().bucket("lisops-local-evidence").build())) {
            minio.deleteBucketPolicy(DeleteBucketPolicyArgs.builder().bucket("lisops-local-evidence").build());
            objects.delete(objectKey);
        }
        if (minio!=null) minio.close();
        if (broker!=null) broker.close();
        if (messageContext!=null) messageContext.close();
    }

    /**
     * 使用官方装配创建真实消息资源，测试结束统一关闭上下文，避免维护另一套工厂配置。
     *
     * @param dependencies 仅包含本次隔离依赖的连接及期限配置
     */
    private void initializeBroker(DependencyProperties dependencies) {
        messageContext=new AnnotationConfigApplicationContext();
        var settings=dependencies.broker();
        TestPropertyValues.of("spring.config.import=classpath:foundation-broker.properties",
                "lisops.dependencies.broker.host="+settings.host(),
                "lisops.dependencies.broker.port="+settings.port(),
                "lisops.dependencies.broker.username="+settings.username(),
                "lisops.dependencies.broker.password="+settings.password(),
                "lisops.dependencies.broker.vhost="+settings.vhost(),
                "lisops.dependencies.broker.timeout="+settings.timeout()).applyTo(messageContext);
        new ConfigDataApplicationContextInitializer().initialize(messageContext);
        messageContext.registerBean(DependencyProperties.class,()->dependencies);
        messageContext.register(RabbitAutoConfiguration.class,RabbitInfrastructureConfiguration.class);
        messageContext.refresh();
        messageFactory=messageContext.getBean(CachingConnectionFactory.class);
    }

    /**
     * 实际解绑后Broker先return再ACK，应用保持待发且不自动修复该绑定。
     *
     * @throws Exception 操作真实 AMQP 队列绑定或关闭测试通道失败
     */
    @Test void realUnroutableAckIsNeverPublished() throws Exception {
        assertThat(broker.publish(pending(),coordinates->{}).published()).isTrue();
        try(var connection=messageFactory.createConnection(); Channel admin=connection.createChannel(false)) {
            admin.queueUnbind(broker.queue(),broker.queue(),"alert");
            try {
                assertThat(broker.topologyAvailable()).isFalse();
                var outcome=broker.publish(pending(),coordinates->{});
                assertThat(outcome.published()).isFalse(); assertThat(outcome.returned()).isTrue(); assertThat(outcome.confirmed()).isTrue();
            } finally { admin.queueBind(broker.queue(),broker.queue(),"alert"); }
        }
        assertThat(broker.topologyAvailable()).isTrue();
    }

    /**
     * 同键条件创建不得覆盖原对象，私有桶对象匿名访问始终拒绝。
     *
     * @throws Exception 操作私有对象存储或发送匿名 HTTP 请求失败
     */
    @Test void privateConditionalObjectCreationIsImmutableAndAnonymousDenied() throws Exception {
        byte[] content="{\"syntheticEvidence\":true}".getBytes(StandardCharsets.UTF_8); objects.create(objectKey,content);
        assertThat(objects.read(objectKey)).containsExactly(content);
        assertThatThrownBy(()->objects.create(objectKey,"{}".getBytes(StandardCharsets.UTF_8))).isInstanceOf(ErrorResponseException.class);
        assertThat(objects.read(objectKey)).containsExactly(content);
        try(var http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build()) {
            var request=HttpRequest.newBuilder(URI.create(storeEndpoint+"/lisops-local-evidence/"+objectKey)).timeout(Duration.ofSeconds(2)).GET().build();
            var response=http.send(request,HttpResponse.BodyHandlers.discarding()); assertThat(response.statusCode()).isEqualTo(403);
        }
    }

    /**
     * 私有桶策略被改成匿名可读时应用拒绝继续使用该桶，不能悄悄暴露证据。
     *
     * @throws Exception 创建合成对象或设置测试桶策略失败
     */
    @Test void publicBucketPolicyDriftIsRejected() throws Exception {
        objects.create(objectKey,"{}".getBytes(StandardCharsets.UTF_8));
        String policy="{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":{\"AWS\":[\"*\"]},\"Action\":[\"s3:GetObject\"],\"Resource\":[\"arn:aws:s3:::lisops-local-evidence/*\"]}]}";
        minio.setBucketPolicy(SetBucketPolicyArgs.builder().bucket("lisops-local-evidence").config(policy).build());
        assertThatThrownBy(()->objects.read(objectKey)).isInstanceOf(IOException.class).hasMessage("EVIDENCE_BUCKET_POLICY_FORBIDDEN");
    }

    /**
     * 创建明确合成的稳定事件与独立attempt。
     * @return 合成发送租约
     */
    private static AlertPublishLease pending() { return new AlertPublishLease(nextId(),nextId(),1,"{}"); }

    /**
     * 只读取必要的环境变量，不输出值。
     * @param name 固定变量名
     * @return 非空设置
     */
    private static String required(String name) {
        String setting=System.getenv(name); if(setting==null || setting.isBlank()) throw new IllegalStateException("Missing isolated test configuration: "+name); return setting;
    }
}
