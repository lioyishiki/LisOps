package io.lisops.foundation.integration;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.lisops.foundation.config.RuntimeProperties;
import io.lisops.foundation.configuration.MessagingConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.amqp.core.AmqpAdmin;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.rabbit.connection.ConnectionNameStrategy;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.amqp.RabbitAutoConfiguration;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.test.util.ReflectionTestUtils;

/** 无需真实消息服务，验证官方装配仍保留项目发布确认、超时和恢复边界。 */
class RabbitInfrastructureConfigurationTest {
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withInitializer(new ConfigDataApplicationContextInitializer())
            .withConfiguration(AutoConfigurations.of(RabbitAutoConfiguration.class))
            .withUserConfiguration(DependencyConfiguration.class, MessagingConfiguration.class)
            .withBean(RuntimeProperties.class, () -> new RuntimeProperties("control-plane", "test", "test", null, null, null))
            .withBean(ObjectMapper.class, ObjectMapper::new)
            .withPropertyValues("spring.config.import=classpath:foundation-broker.properties", "lisops.role=control-plane",
                    "lisops.dependencies.diagnostic-token=synthetic-only-diagnostic-secret");

    /** 官方工厂和模板各只有一个，原有连接期限、确认、退回和恢复策略保持一致。 */
    @Test void officialFactoryAndTemplatePreserveProtocolAndPublishBoundaries() {
        configuredRunner().run(context -> {
            assertThat(context).hasNotFailed().hasSingleBean(ConnectionFactory.class)
                    .hasSingleBean(CachingConnectionFactory.class).hasSingleBean(RabbitTemplate.class)
                    .doesNotHaveBean(AmqpAdmin.class);
            var factory = context.getBean(CachingConnectionFactory.class);
            var nativeFactory = factory.getRabbitConnectionFactory();
            var template = context.getBean(RabbitTemplate.class);
            assertThat(template.getConnectionFactory()).isSameAs(factory);
            assertThat(nativeFactory.getHost()).isEqualTo("broker.example.test");
            assertThat(nativeFactory.getPort()).isEqualTo(5673);
            assertThat(nativeFactory.getUsername()).isEqualTo("synthetic-user");
            assertThat(nativeFactory.getVirtualHost()).isEqualTo("synthetic-vhost");
            assertThat(nativeFactory.getConnectionTimeout()).isEqualTo(300);
            assertThat(nativeFactory.getHandshakeTimeout()).isEqualTo(300);
            assertThat(nativeFactory.getChannelRpcTimeout()).isEqualTo(300);
            assertThat(nativeFactory.getRequestedHeartbeat()).isEqualTo(5);
            assertThat(nativeFactory.isAutomaticRecoveryEnabled()).isFalse();
            assertThat(nativeFactory.isTopologyRecoveryEnabled()).isFalse();
            assertThat(factory.isPublisherConfirms()).isTrue();
            assertThat(factory.isSimplePublisherConfirms()).isFalse();
            assertThat(factory.isPublisherReturns()).isTrue();
            assertThat(template.isMandatoryFor(new Message(new byte[0], new MessageProperties()))).isTrue();
            assertThat(ReflectionTestUtils.getField(template, "retryTemplate")).isNull();
            var connectionName = context.getBean(ConnectionNameStrategy.class);
            assertThat(ReflectionTestUtils.getField(factory, "connectionNameStrategy")).isSameAs(connectionName);
            assertThat(connectionName.obtainNewConnectionName(factory)).isEqualTo("lisops-amqp");
            String factoryConfiguration = context.getBeanFactory().getBeanDefinition("rabbitConnectionFactory").getFactoryBeanName();
            assertThat(context.getBean(factoryConfiguration).getClass().getPackageName())
                    .isEqualTo(RabbitAutoConfiguration.class.getPackageName());
            String templateConfiguration = context.getBeanFactory().getBeanDefinition("rabbitTemplate").getFactoryBeanName();
            assertThat(context.getBean(templateConfiguration).getClass().getPackageName())
                    .isEqualTo(RabbitAutoConfiguration.class.getPackageName());
        });
    }

    /** 选择消息模块时，缺失外部配置必须阻止启动。 */
    @Test void missingSelectedBrokerRejectsStartup() {
        runner.run(context -> assertThat(context).hasFailed());
    }

    /** 官方属性映射不能使示例密码绕过项目严格认证校验。 */
    @Test void selectedBrokerRejectsPlaceholderSecrets() {
        configuredRunner().withPropertyValues("lisops.dependencies.broker.password=changeme")
                .run(context -> assertThat(context).hasFailed());
    }

    /**
     * 外部地址、端口和调用期限继续由项目配置边界严格裁决。
     *
     * @param host 无效地址或边界验证所需的有效主机名
     * @param port 待校验的 TCP 端口
     * @param timeout 待校验的连接、握手及通道 RPC 期限
     */
    @ParameterizedTest
    @CsvSource({"bad_host,5672,100ms", "localhost,0,100ms", "localhost,65536,100ms",
            "localhost,5672,99ms", "localhost,5672,5001ms"})
    void selectedBrokerRejectsInvalidExternalSettings(String host, int port, String timeout) {
        configuredRunner().withPropertyValues("lisops.dependencies.broker.host=" + host,
                "lisops.dependencies.broker.port=" + port, "lisops.dependencies.broker.timeout=" + timeout)
                .run(context -> assertThat(context).hasFailed());
    }

    /**
     * 提供不会触发真实网络访问的合成消息配置，验证属性资源与官方装配链路。
     *
     * @return 包含完整合成连接配置的独立上下文运行器
     */
    private ApplicationContextRunner configuredRunner() {
        return runner.withPropertyValues("lisops.dependencies.broker.host=broker.example.test",
                "lisops.dependencies.broker.port=5673", "lisops.dependencies.broker.username=synthetic-user",
                "lisops.dependencies.broker.password=synthetic-only-broker-secret",
                "lisops.dependencies.broker.vhost=synthetic-vhost", "lisops.dependencies.broker.timeout=300ms");
    }
}
