package io.lisops.controlplane.infrastructure.storage;

import static org.assertj.core.api.Assertions.assertThat;

import io.lisops.controlplane.evidence.integration.EvidenceObjectStore;
import io.lisops.foundation.config.RuntimeProperties;
import io.lisops.foundation.health.DependencyProbe;
import io.lisops.foundation.integration.DependencyProperties;
import io.minio.MinioClient;
import java.net.URI;
import java.time.Duration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicReference;
import okhttp3.OkHttpClient;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.test.util.ReflectionTestUtils;

/** 在不连接对象存储服务的情况下固定客户端共享、关闭所有权和测试入口门控。 */
class ObjectStorageConfigurationTest {
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(ObjectStorageConfiguration.class, EvidenceObjectStore.class)
            .withBean(DependencyProperties.class, () -> dependencies(Duration.ofMillis(300)))
            .withBean(RuntimeProperties.class,
                    () -> new RuntimeProperties("control-plane", "storage-test", "test", null, null, null))
            .withPropertyValues("lisops.role=control-plane");

    /**
     * 两种存储视图共享真实 SDK 客户端，关闭上下文后实际传输执行器必须停止。
     */
    @Test void fixtureAndEvidenceShareOneContainerOwnedClient() {
        var transportExecutor = new AtomicReference<ExecutorService>();
        runner.run(context -> {
            assertThat(context).hasNotFailed().hasSingleBean(MinioClient.class);
            var client = context.getBean(MinioClient.class);
            var asyncClient = ReflectionTestUtils.getField(client, "asyncClient");
            var transport = (OkHttpClient) ReflectionTestUtils.getField(asyncClient, "httpClient");
            transportExecutor.set(transport.dispatcher().executorService());
            assertThat(context.getBean(ObjectStorage.class)).extracting("client").isSameAs(client);
            assertThat(context.getBean(EvidenceObjectStore.class)).extracting("client").isSameAs(client);
            assertThat(context.getBean(DependencyProbe.class).name()).isEqualTo("objects");
            assertThat(context).doesNotHaveBean(ObjectFixtureController.class);
            assertThat(transportExecutor.get().isShutdown()).isFalse();
        });
        assertThat(transportExecutor.get().isShutdown()).isTrue();
    }

    /** 基础夹具必须同时满足测试 profile 和控制面角色，避免在正常环境暴露写入入口。 */
    @Test void fixtureRequiresFoundationProfileAndControlPlaneRole() {
        runner.withInitializer(context -> context.getEnvironment().setActiveProfiles("foundation-test"))
                .run(context -> assertThat(context).hasSingleBean(ObjectFixtureController.class));
        runner.withInitializer(context -> context.getEnvironment().setActiveProfiles("foundation-test"))
                .withPropertyValues("lisops.role=agent-gateway")
                .run(context -> assertThat(context).doesNotHaveBean(ObjectFixtureController.class)
                        .doesNotHaveBean(DependencyProbe.class));
    }

    /** 超时低于原有最小预算时必须在启动阶段拒绝，不能因去除自动装配而遗漏参数校验。 */
    @Test void invalidStoreConfigurationFailsBeforeClientAllocation() {
        new ApplicationContextRunner().withUserConfiguration(ObjectStorageConfiguration.class)
                .withBean(DependencyProperties.class, () -> dependencies(Duration.ofMillis(99)))
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure()).hasRootCauseInstanceOf(IllegalArgumentException.class)
                            .hasStackTraceContaining("lisops.dependencies.timeout must be 100ms..5s");
                });
    }

    /**
     * 构造不会接入真实存储的合成配置，明确隔离测试地址和身份。
     *
     * @param timeout 本次需要验证的依赖超时预算
     * @return 仅含对象存储字段的合成配置
     */
    private static DependencyProperties dependencies(Duration timeout) {
        return new DependencyProperties(null, null, null,
                new DependencyProperties.Store(URI.create("http://storage.example.test:9000"),
                        "synthetic-access", "synthetic-storage-secret", timeout), null, null);
    }

}
