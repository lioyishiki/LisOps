package io.lisops.controlplane.identity;

import io.lisops.contracts.EntityId;
import io.lisops.controlplane.identity.configuration.AuthorizationConfiguration;
import io.lisops.controlplane.identity.controller.AuthenticationController;
import io.lisops.controlplane.identity.controller.IdentityManagementController;
import io.lisops.controlplane.identity.dto.IdentityDtos;
import io.lisops.controlplane.identity.integration.AuthorizationInterceptor;
import io.lisops.controlplane.identity.integration.LoginNonces;
import io.lisops.controlplane.identity.service.AuthenticationService;
import io.lisops.controlplane.identity.service.IdentityManagementService;
import io.lisops.controlplane.identity.service.SecurityAccess;
import io.lisops.controlplane.identity.service.SessionRevocationService;
import io.lisops.foundation.config.RuntimeProperties;
import io.lisops.foundation.health.HealthController;
import io.lisops.foundation.health.ReadinessState;
import io.lisops.foundation.http.ApiException;
import io.lisops.foundation.http.ApiExceptionHandler;
import io.lisops.foundation.http.FoundationTestController;
import io.lisops.foundation.http.IdentityController;
import io.lisops.foundation.http.TraceFilter;
import io.lisops.foundation.observability.TracePropagation;
import io.lisops.foundation.observability.TracingConfiguration;
import io.lisops.foundation.registry.ServiceRegistry;
import io.lisops.foundation.security.BrowserBoundaryFilter;
import io.lisops.foundation.security.BrowserSecurityProperties;
import io.lisops.foundation.security.BrowserSessions;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.servlet.http.HttpServletRequest;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.boot.web.embedded.tomcat.TomcatServletWebServerFactory;
import org.springframework.boot.web.servlet.ServletRegistrationBean;
import org.springframework.boot.web.servlet.context.AnnotationConfigServletWebServerApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.servlet.DispatcherServlet;
import org.springframework.web.servlet.HandlerExceptionResolver;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;
import static io.lisops.controlplane.support.TestEntityIds.nextId;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 经真实 Tomcat 路由验证路径别名、浏览器证明与权限链不可绕过。 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AuthorizationHttpBoundaryTest {
    private static final String ORIGIN = "http://localhost:5173";
    private static final String SERVICE_TOKEN = "s".repeat(32);
    private static final String COOKIE_TOKEN = "t".repeat(43);
    private static final EntityId USER = nextId();
    private static final UUID SESSION = UUID.randomUUID();
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private AnnotationConfigServletWebServerApplicationContext context;
    private URI base;
    private SecurityAccess access;
    private BrowserSessions sessions;
    private SessionRevocationService revocations;

    /** 启动真实回环 HTTP 服务，使测试经过 Tomcat 路径解析和 Spring 路由。 */
    @BeforeAll void startRealTomcatAndSpringRouting() {
        context = new AnnotationConfigServletWebServerApplicationContext(HttpConfiguration.class);
        base = URI.create("http://127.0.0.1:" + context.getWebServer().getPort());
        access = context.getBean(SecurityAccess.class);
        sessions = context.getBean(BrowserSessions.class);
        revocations = context.getBean(SessionRevocationService.class);
    }

    /** 关闭测试 HTTP 上下文并释放监听端口。 */
    @AfterAll void stopListener() { if (context != null) context.close(); }

    /** 重置认证替身，要求 Cookie、服务身份和 CSRF 按当前测试基线验证。 */
    @BeforeEach void resetAuthenticationBoundary() {
        reset(access, sessions, revocations);
        when(access.current()).thenAnswer(invocation -> {
            var request = ((ServletRequestAttributes) RequestContextHolder.currentRequestAttributes()).getRequest();
            if (!COOKIE_TOKEN.equals(BrowserSessions.cookie(request, "lisops_local_session"))) throw BrowserSessions.anonymous();
            return new IdentityDtos.Principal(USER, "operator", Set.of("identity:manage"), "current");
        });
        doAnswer(invocation -> { access.current(); return null; }).when(access).requireAction(anyString());
        when(sessions.token(any())).thenAnswer(invocation -> BrowserSessions.cookie(invocation.getArgument(0), "lisops_local_session"));
        when(sessions.subject(COOKIE_TOKEN)).thenReturn(new BrowserSessions.Subject(USER, "current", 1, Long.MAX_VALUE, SESSION.toString(), "digest"));
        doAnswer(invocation -> {
            HttpServletRequest request = invocation.getArgument(0);
            if (!"csrf".equals(request.getHeader("X-CSRF-Token"))) throw new ApiException("CSRF_REJECTED", "denied", HttpStatus.FORBIDDEN);
            return null;
        }).when(sessions).requireCsrf(any());
    }

    /**
     * 验证匿名调用不能借矩阵参数、编码或路径归并别名访问权限接口。
     *
     * @throws Exception 真实 HTTP 请求的构造、发送或响应处理失败
     */
    @Test void anonymousPermissionsCannotUseAnyServletRoutingAlias() throws Exception {
        assertStatus(401, get("/api/v1/permissions", true, false));
        for (String path : List.of("/api/v1;x/permissions", "/api/v1/permissions;x", "/api/v1%3Bx/permissions",
                "/api/%76%31/permissions", "/api//v1/permissions", "/api/./v1/permissions", "/api/x/../v1/permissions")) {
            clearInvocations(access, sessions);
            assertStatus(403, get(path, true, false));
            verifyNoInteractions(access, sessions);
        }
    }

    /**
     * 验证矩阵路径退出请求在来源和服务身份各种组合下均不得触发业务。
     *
     * @throws Exception 真实 HTTP 请求的构造、发送或响应处理失败
     */
    @Test void matrixLogoutNeverDispatchesWithMissingOrUntrustedBrowserProofs() throws Exception {
        for (String origin : List.of(ORIGIN, "http://untrusted.invalid", "absent")) {
            for (boolean service : List.of(true, false)) {
                assertStatus(403, post("/api/v1;x/auth/logout", origin, service, true, null));
            }
        }
        assertStatus(403, post("/api/v1/auth/logout;x", ORIGIN, true, true, "csrf"));
        verifyNoInteractions(access, sessions, revocations);
    }

    /**
     * 验证正常退出同时要求可信来源、服务身份、会话和 CSRF，缺一不允许撤销。
     *
     * @throws Exception 真实 HTTP 请求的构造、发送或响应处理失败
     */
    @Test void ordinaryLogoutRequiresOriginServiceSessionAndCsrfBeforeMutation() throws Exception {
        assertStatus(403, post("/api/v1/auth/logout", "absent", true, true, "csrf"));
        assertStatus(403, post("/api/v1/auth/logout", "http://untrusted.invalid", true, true, "csrf"));
        assertStatus(401, post("/api/v1/auth/logout", ORIGIN, false, true, "csrf"));
        assertStatus(401, post("/api/v1/auth/logout", ORIGIN, true, false, "csrf"));
        assertStatus(403, post("/api/v1/auth/logout", ORIGIN, true, true, null));
        verify(sessions).requireCsrf(any());
        verifyNoInteractions(revocations);
        assertStatus(200, post("/api/v1/auth/logout", ORIGIN, true, true, "csrf"));
        verify(revocations).revoke(SESSION, USER);
        verify(sessions).revoke(COOKIE_TOKEN);
        verify(sessions).clearSessionCookie(any());
    }

    /**
     * 验证业务读取要求当前动作权限，明确公开的基础接口仍可匿名访问。
     *
     * @throws Exception 真实 HTTP 请求的构造、发送或响应处理失败
     */
    @Test void ordinaryReadRequiresCurrentActionWhilePublicFoundationRoutesRemainPublic() throws Exception {
        assertStatus(200, get("/api/v1/permissions", true, true));
        verify(access).requireAction("identity:manage");
        doThrow(new ApiException("FORBIDDEN", "denied", HttpStatus.FORBIDDEN)).when(access).requireAction("identity:manage");
        assertStatus(403, get("/api/v1/permissions", true, true));
        clearInvocations(access, sessions);
        assertStatus(200, get("/api/v1/identity", false, false));
        assertStatus(200, get("/livez", false, false));
        assertStatus(200, send(HttpRequest.newBuilder(base.resolve("/foundation/http/validate"))
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString("{\"label\":\"valid\"}"))));
        verifyNoInteractions(access, sessions);
    }

    /**
     * 超过 2^53 的路径与 JSON 角色身份经实际 MVC 绑定和响应序列化后保持每一位。
     *
     * @throws Exception 执行真实 HTTP 请求或解析身份边界响应失败
     */
    @Test void decimalEntityIdsRemainExactAcrossRealHttpRequestsAndResponses() throws Exception {
        var identities = context.getBean(IdentityManagementService.class);
        EntityId userId = EntityId.parse("9007199254740993");
        EntityId roleId = EntityId.parse("9223372036854775807");
        var change = new IdentityDtos.UpdateUser(true, Set.of(roleId));
        when(identities.updateUser(userId, change)).thenReturn(new IdentityDtos.UserView(userId, "precision", true,
                Set.of(roleId), 0, java.time.Instant.parse("2026-01-01T00:00:00Z")));
        HttpResponse<String> response = updateUser(userId.toString(), "\"" + roleId + "\"");
        assertStatus(200, response);
        var user = new com.fasterxml.jackson.databind.ObjectMapper().readTree(response.body()).path("data");
        assertTrue(user.path("id").isTextual());
        assertEquals(userId.toString(), user.path("id").textValue());
        assertEquals(roleId.toString(), user.path("roleIds").get(0).textValue());
        assertTrue(user.path("permissionVersion").isIntegralNumber());
        verify(identities).updateUser(userId, change);
    }

    /**
     * 非规范、溢出和数值身份在 HTTP 参数或 JSON 边界拒绝，业务写入不能被调用。
     *
     * @throws Exception 执行真实 HTTP 请求或解析身份边界响应失败
     */
    @Test void invalidEntityIdsNeverReachIdentityMutation() throws Exception {
        var identities = context.getBean(IdentityManagementService.class);
        clearInvocations(identities);
        for (String invalid : List.of("0", "01", "-1", "1e3", "9223372036854775808", "11111111-1111-4111-8111-111111111111")) {
            assertStatus(400, updateUser(invalid, "\"1\""));
            assertStatus(400, updateUser("1", "\"" + invalid + "\""));
        }
        assertStatus(400, updateUser("1", "9007199254740993"));
        verifyNoInteractions(identities);
    }

    /**
     * 通过既有浏览器证明发送实体更新正文，使验证覆盖真实 MVC 和 Jackson。
     * @param userId 路径中的原始用户身份
     * @param roleJson 单个角色身份的完整 JSON 文本
     * @return 标准 HTTP 响应
     * @throws Exception 请求发送或响应读取失败
     */
    private HttpResponse<String> updateUser(String userId, String roleJson) throws Exception {
        return send(headers(HttpRequest.newBuilder(base.resolve("/api/v1/users/" + userId)), true, true)
                .header("Origin", ORIGIN).header("X-CSRF-Token", "csrf").header("Content-Type", "application/json")
                .method("PATCH", HttpRequest.BodyPublishers.ofString("{\"enabled\":true,\"roleIds\":[" + roleJson + "]}")));
    }

    /**
     * 按用例控制内部服务身份与会话 Cookie，发送真实 GET 请求。
     *
     * @param path 相对于测试 HTTP 服务的请求路径及可选查询字符串
     * @param service 测试请求是否携带正确内部服务身份
     * @param authenticated 测试请求是否携带当前会话 Cookie
     * @return 真实测试 HTTP 服务返回的状态、响应头和文本响应体
     * @throws Exception 真实 HTTP 请求的构造、发送或响应处理失败
     */
    private HttpResponse<String> get(String path, boolean service, boolean authenticated) throws Exception {
        return send(headers(HttpRequest.newBuilder(URI.create(base + path)), service, authenticated).GET());
    }

    /**
     * 按用例组合来源、会话及 CSRF 证明，发送无请求体的真实 POST。
     *
     * @param path 相对于测试 HTTP 服务的请求路径及可选查询字符串
     * @param origin 测试请求的 Origin；absent 表示不发送该头
     * @param service 测试请求是否携带正确内部服务身份
     * @param authenticated 测试请求是否携带当前会话 Cookie
     * @param csrf 当前会话对应的 CSRF 令牌
     * @return 真实测试 HTTP 服务返回的状态、响应头和文本响应体
     * @throws Exception 真实 HTTP 请求的构造、发送或响应处理失败
     */
    private HttpResponse<String> post(String path, String origin, boolean service, boolean authenticated, String csrf) throws Exception {
        var request = headers(HttpRequest.newBuilder(URI.create(base + path)), service, authenticated);
        if (!origin.equals("absent")) request.header("Origin", origin);
        if (csrf != null) request.header("X-CSRF-Token", csrf);
        return send(request.POST(HttpRequest.BodyPublishers.noBody()));
    }

    /**
     * 仅添加用例指定的服务身份和会话 Cookie，保留缺失证明的测试路径。
     *
     * @param request 待追加请求头或发送的 HTTP 请求构造器
     * @param service 测试请求是否携带正确内部服务身份
     * @param authenticated 测试请求是否携带当前会话 Cookie
     * @return 已经加入用例指定服务身份和会话 Cookie 的原请求构造器
     */
    private static HttpRequest.Builder headers(HttpRequest.Builder request, boolean service, boolean authenticated) {
        if (service) request.header("X-Lisops-Service-Token", SERVICE_TOKEN);
        if (authenticated) request.header("Cookie", "lisops_local_session=" + COOKIE_TOKEN);
        return request;
    }

    /**
     * 为请求设置有限超时并经真实 HTTP 客户端取得响应。
     *
     * @param request 待追加请求头或发送的 HTTP 请求构造器
     * @return 真实测试 HTTP 服务返回的状态、响应头和文本响应体
     * @throws Exception 真实 HTTP 请求的构造、发送或响应处理失败
     */
    private HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
        return client.send(request.timeout(Duration.ofSeconds(5)).build(), HttpResponse.BodyHandlers.ofString());
    }

    /**
     * 核对预期 HTTP 状态，失败时附上请求地址与响应以便定位。
     *
     * @param expected 测试预期的 HTTP 状态码
     * @param response 待断言状态的真实 HTTP 响应
     */
    private static void assertStatus(int expected, HttpResponse<String> response) {
        assertEquals(expected, response.statusCode(), () -> response.uri() + ": " + response.body());
    }

    /** 构造仅监听回环地址的真实 HTTP 测试容器与可控业务依赖。 */
    @Configuration(proxyBeanMethods = false)
    @EnableWebMvc
    @Import({io.lisops.controlplane.support.EntityIdWebTestConfiguration.class, AuthorizationConfiguration.class, AuthorizationInterceptor.class, AuthenticationController.class,
            IdentityManagementController.class, IdentityController.class, HealthController.class, ApiExceptionHandler.class, TracingConfiguration.class, TracePropagation.class})
    static class HttpConfiguration {
        /**
         * 创建仅监听回环地址的随机端口 Tomcat 服务。
         *
         * @return 仅监听回环地址且使用随机空闲端口的测试容器工厂
         */
        @Bean TomcatServletWebServerFactory server() {
            var factory = new TomcatServletWebServerFactory(0);
            factory.setAddress(java.net.InetAddress.getLoopbackAddress());
            return factory;
        }
        /**
         * 提供真实 Spring MVC 请求分派器。
         *
         * @return 真实 Spring MVC 请求分派器
         */
        @Bean DispatcherServlet dispatcherServlet() { return new DispatcherServlet(); }
        /**
         * 将分派器映射到根路径并在启动时加载。
         *
         * @param dispatcher 需要映射到根路径的 Spring MVC 请求分派器
         * @return 根路径映射且启动时加载的分派器注册对象
         */
        @Bean ServletRegistrationBean<DispatcherServlet> dispatcherRegistration(DispatcherServlet dispatcher) {
            var registration = new ServletRegistrationBean<>(dispatcher, "/");
            registration.setLoadOnStartup(1);
            return registration;
        }
        /**
         * 提供控制面测试运行身份，用于真实过滤器链。
         *
         * @return 角色为 control-plane 的隔离测试运行配置
         */
        @Bean RuntimeProperties runtime() { return new RuntimeProperties("control-plane", "test", "test", null, null, null); }
        /**
         * 构造真实请求追踪过滤器及独立指标注册表。
         *
         * @param runtime 当前组件角色、环境与监听地址等运行配置
         * @param tracing 与生产相同的 SDK 传播边界
         * @return 使用独立指标注册表的真实请求追踪过滤器
         */
        @Bean TraceFilter trace(RuntimeProperties runtime, TracePropagation tracing) { return new TraceFilter(runtime, new SimpleMeterRegistry(), tracing); }
        /**
         * 构造真实浏览器安全过滤器，限定可信来源并允许测试回环 HTTP。
         *
         * @param runtime 当前组件角色、环境与监听地址等运行配置
         * @param handlerExceptionResolver 将浏览器边界异常映射为统一响应的解析器
         * @return 限制可信来源、服务身份且允许测试回环 HTTP 的安全过滤器
         */
        @Bean BrowserBoundaryFilter browserBoundary(RuntimeProperties runtime, HandlerExceptionResolver handlerExceptionResolver) {
            var properties = new BrowserSecurityProperties(List.of(ORIGIN), true, SERVICE_TOKEN, Path.of("."), "key", "key-id");
            return new BrowserBoundaryFilter(properties, runtime, handlerExceptionResolver);
        }
        /**
         * 提供公开基础接口，验证业务授权不会误保护公开基础路由。
         *
         * @return 公开基础测试接口控制器
         */
        @Bean FoundationTestController foundationTestController() { return new FoundationTestController(); }
        /**
         * 提供可按请求 Cookie 与动作调整的授权测试替身。
         *
         * @return 可按测试身份控制动作与资源范围的授权组件
         */
        @Bean SecurityAccess securityAccess() { return mock(SecurityAccess.class); }
        /**
         * 提供可断言 CSRF、令牌撤销与 Cookie 清理行为的会话替身。
         *
         * @return 供测试使用的会话组件
         */
        @Bean BrowserSessions browserSessions() { return mock(BrowserSessions.class); }
        /**
         * 提供登录服务替身，避免路由测试触达真实身份存储。
         *
         * @return 已装配可控恢复、时钟及认证依赖的登录服务
         */
        @Bean AuthenticationService authenticationService() { return mock(AuthenticationService.class); }
        /**
         * 提供登录挑战替身，保持公开认证入口可装配。
         *
         * @return 用于真实路由装配的登录挑战替身
         */
        @Bean LoginNonces loginNonces() { return mock(LoginNonces.class); }
        /**
         * 提供可核对退出副作用的数据库会话撤销替身。
         *
         * @return 可断言数据库退出副作用的撤销服务替身
         */
        @Bean SessionRevocationService sessionRevocationService() { return mock(SessionRevocationService.class); }
        /**
         * 提供身份业务替身，避免权限接口测试执行实际变更。
         *
         * @return 供路由测试装配的身份业务替身
         */
        @Bean IdentityManagementService identityManagementService() { return mock(IdentityManagementService.class); }
        /**
         * 提供独立就绪状态，支持公开健康路由测试。
         *
         * @return 测试上下文独立使用的就绪状态
         */
        @Bean ReadinessState readinessState() { return mock(ReadinessState.class); }
        /**
         * 提供服务发现替身，避免 HTTP 边界测试连接外部注册中心。
         *
         * @return 无需连接外部注册中心的服务发现替身
         */
        @Bean ServiceRegistry serviceRegistry() { return mock(ServiceRegistry.class); }
    }
}
