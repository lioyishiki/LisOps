package io.lisops.apigateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

import io.lisops.foundation.integration.NamespacedRedis;
import io.lisops.foundation.registry.ServiceRegistry;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyPairGenerator;
import java.util.Base64;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.web.reactive.context.ReactiveWebServerApplicationContext;
import org.springframework.cloud.gateway.filter.NettyRoutingFilter;
import org.springframework.cloud.gateway.filter.NettyWriteResponseFilter;
import org.springframework.context.ApplicationContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.util.ClassUtils;

/** 以真实应用入口启动 Netty，验证官方自动装配和运行接口没有依赖 Servlet 或外部设施。 */
@SpringBootTest(classes = ApiGatewayApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"spring.config.name=gateway-context-test", "server.address=127.0.0.1",
                "spring.main.web-application-type=reactive",
                "spring.cloud.gateway.server.webflux.filter.json-to-grpc.enabled=false", "lisops.role=api-gateway",
                "lisops.instance-id=gateway-context-test", "lisops.environment=test",
                "lisops.http.host=127.0.0.1", "lisops.http.port=18081",
                "lisops.security.local-loopback-http=true",
                "lisops.security.allowed-origins=http://127.0.0.1:18081",
                "lisops.dependencies.nacos.host=127.0.0.1", "lisops.dependencies.nacos.port=8848",
                "lisops.dependencies.nacos.username=test", "lisops.dependencies.redis.host=127.0.0.1",
                "lisops.dependencies.redis.port=6379", "lisops.dependencies.redis.timeout=1s",
                "spring.cloud.nacos.discovery.enabled=false",
                "spring.cloud.service-registry.auto-registration.enabled=false"})
class ApiGatewayApplicationTest {
    private static final String DIAGNOSTIC_TOKEN = UUID.randomUUID().toString();

    @Autowired private ApplicationContext context;
    @LocalServerPort private int port;
    @MockitoBean private ServiceRegistry registry;
    @MockitoBean private NamespacedRedis redis;

    /**
     * 为配置校验生成本轮测试材料，不读取开发者的连接信息或秘密。
     *
     * @param properties 当前测试上下文的动态属性登记器
     * @throws GeneralSecurityException 本机无法生成用于配置校验的 Ed25519 公钥
     */
    @DynamicPropertySource
    static void configuration(DynamicPropertyRegistry properties) throws GeneralSecurityException {
        properties.add("lisops.dependencies.diagnostic-token", () -> DIAGNOSTIC_TOKEN);
        String nacosPassword = UUID.randomUUID().toString();
        String redisPassword = UUID.randomUUID().toString();
        String serviceToken = UUID.randomUUID().toString();
        properties.add("lisops.dependencies.nacos.password", () -> nacosPassword);
        properties.add("lisops.dependencies.redis.password", () -> redisPassword);
        properties.add("lisops.security.service-token", () -> serviceToken);
        properties.add("lisops.security.recovery-directory", () -> Path.of(System.getProperty("java.io.tmpdir")).toAbsolutePath());
        String publicKey = Base64.getEncoder().encodeToString(
                KeyPairGenerator.getInstance("Ed25519").generateKeyPair().getPublic().getEncoded());
        properties.add("lisops.security.recovery-public-key", () -> publicKey);
        properties.add("lisops.security.recovery-key-id", () -> "gateway-context-test");
    }

    /** 外部服务不可用只影响就绪，不妨碍本地入口和身份边界验证。 */
    @BeforeEach void unavailableDependencies() {
        when(registry.failureCode()).thenReturn("GRPC_UNAVAILABLE");
    }

    /** 实际入口必须使用响应式上下文和官方 Netty 代理过滤器，且不加载 Servlet 容器。 */
    @Test void actualApplicationUsesOfficialReactiveGateway() {
        assertThat(context).isInstanceOf(ReactiveWebServerApplicationContext.class);
        assertThat(context.getBeansOfType(NettyRoutingFilter.class)).hasSize(1);
        assertThat(context.getBeansOfType(NettyWriteResponseFilter.class)).hasSize(1);
        assertThat(ClassUtils.isPresent("org.springframework.web.servlet.DispatcherServlet", getClass().getClassLoader())).isFalse();
        assertThat(ClassUtils.isPresent("jakarta.servlet.Servlet", getClass().getClassLoader())).isFalse();
        assertThat(ClassUtils.isPresent("feign.Feign", getClass().getClassLoader())).isFalse();
        assertThat(context.getBeanDefinitionNames())
                .noneMatch(name -> name.startsWith("io.lisops.foundation.remote.AgentRemoteApis$"));
        browser().get().uri("/api/v1/identity").header("X-Request-Id", "runtime-identity").exchange()
                .expectStatus().isOk().expectHeader().valueEquals("X-Request-Id", "runtime-identity")
                .expectBody().jsonPath("$.data.role").isEqualTo("api-gateway")
                .jsonPath("$.requestId").isEqualTo("runtime-identity");
    }

    /** 真实内部入口必须继续校验独立诊断身份，不能因安全链迁移而公开。 */
    @Test void actualManagementEndpointRemainsProtected() {
        browser().get().uri("/internal/diagnostics").header("X-Request-Id", "runtime-denied").exchange()
                .expectStatus().isUnauthorized().expectBody().jsonPath("$.code").isEqualTo("UNAUTHENTICATED")
                .jsonPath("$.requestId").isEqualTo("runtime-denied");
        browser().get().uri("/internal/diagnostics").header("X-Lisops-Diagnostic-Token", DIAGNOSTIC_TOKEN).exchange()
                .expectStatus().isOk().expectBody().jsonPath("$.data.registryCode").isEqualTo("GRPC_UNAVAILABLE");
    }

    /** 无匹配路由时仍返回公共错误信封，而不是框架默认错误页。 */
    @Test void actualUnknownRouteUsesPublicErrorEnvelope() {
        browser().get().uri("/unknown-runtime-route").header("X-Request-Id", "runtime-missing").exchange()
                .expectStatus().isNotFound().expectBody().jsonPath("$.code").isEqualTo("NOT_FOUND")
                .jsonPath("$.requestId").isEqualTo("runtime-missing");
    }

    /** @return 连接本轮真实随机监听端口的客户端 */
    private WebTestClient browser() {
        return WebTestClient.bindToServer().baseUrl("http://127.0.0.1:" + port).build();
    }
}
