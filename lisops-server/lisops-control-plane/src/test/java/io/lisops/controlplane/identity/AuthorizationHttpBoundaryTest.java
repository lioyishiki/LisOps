package io.lisops.controlplane.identity;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import io.lisops.foundation.config.RuntimeProperties;
import io.lisops.foundation.health.HealthController;
import io.lisops.foundation.health.ReadinessState;
import io.lisops.foundation.http.ApiException;
import io.lisops.foundation.http.ApiExceptionHandler;
import io.lisops.foundation.http.FoundationTestController;
import io.lisops.foundation.http.IdentityController;
import io.lisops.foundation.http.TraceFilter;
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
import org.springframework.boot.web.servlet.context.AnnotationConfigServletWebServerApplicationContext;
import org.springframework.boot.web.servlet.ServletRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.servlet.DispatcherServlet;
import org.springframework.web.servlet.HandlerExceptionResolver;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

/** 经真实 Tomcat 路由验证路径别名、浏览器证明与权限链不可绕过。 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AuthorizationHttpBoundaryTest {
    private static final String ORIGIN = "http://localhost:5173";
    private static final String SERVICE_TOKEN = "s".repeat(32);
    private static final String COOKIE_TOKEN = "t".repeat(43);
    private static final UUID USER = UUID.randomUUID();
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
            return new SecurityAccess.Principal(USER, "operator", Set.of("identity:manage"), "current");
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

    /** 验证匿名调用不能借矩阵参数、编码或路径归并别名访问权限接口。 */
    @Test void anonymousPermissionsCannotUseAnyServletRoutingAlias() throws Exception {
        assertStatus(401, get("/api/v1/permissions", true, false));
        for (String path : List.of("/api/v1;x/permissions", "/api/v1/permissions;x", "/api/v1%3Bx/permissions",
                "/api/%76%31/permissions", "/api//v1/permissions", "/api/./v1/permissions", "/api/x/../v1/permissions")) {
            clearInvocations(access, sessions);
            assertStatus(403, get(path, true, false));
            verifyNoInteractions(access, sessions);
        }
    }

    /** 验证矩阵路径退出请求在来源和服务身份各种组合下均不得触发业务。 */
    @Test void matrixLogoutNeverDispatchesWithMissingOrUntrustedBrowserProofs() throws Exception {
        for (String origin : List.of(ORIGIN, "http://untrusted.invalid", "absent")) {
            for (boolean service : List.of(true, false)) {
                assertStatus(403, post("/api/v1;x/auth/logout", origin, service, true, null));
            }
        }
        assertStatus(403, post("/api/v1/auth/logout;x", ORIGIN, true, true, "csrf"));
        verifyNoInteractions(access, sessions, revocations);
    }

    /** 验证正常退出同时要求可信来源、服务身份、会话和 CSRF，缺一不允许撤销。 */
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

    /** 验证业务读取要求当前动作权限，明确公开的基础接口仍可匿名访问。 */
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

    /** 按用例控制内部服务身份与会话 Cookie，发送真实 GET 请求。 */
    private HttpResponse<String> get(String path, boolean service, boolean authenticated) throws Exception {
        return send(headers(HttpRequest.newBuilder(URI.create(base + path)), service, authenticated).GET());
    }

    /** 按用例组合来源、会话及 CSRF 证明，发送无请求体的真实 POST。 */
    private HttpResponse<String> post(String path, String origin, boolean service, boolean authenticated, String csrf) throws Exception {
        var request = headers(HttpRequest.newBuilder(URI.create(base + path)), service, authenticated);
        if (!origin.equals("absent")) request.header("Origin", origin);
        if (csrf != null) request.header("X-CSRF-Token", csrf);
        return send(request.POST(HttpRequest.BodyPublishers.noBody()));
    }

    /** 仅添加用例指定的服务身份和会话 Cookie，保留缺失证明的测试路径。 */
    private static HttpRequest.Builder headers(HttpRequest.Builder request, boolean service, boolean authenticated) {
        if (service) request.header("X-Lisops-Service-Token", SERVICE_TOKEN);
        if (authenticated) request.header("Cookie", "lisops_local_session=" + COOKIE_TOKEN);
        return request;
    }

    /** 为请求设置有限超时并经真实 HTTP 客户端取得响应。 */
    private HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
        return client.send(request.timeout(Duration.ofSeconds(5)).build(), HttpResponse.BodyHandlers.ofString());
    }

    /** 核对预期 HTTP 状态，失败时附上请求地址与响应以便定位。 */
    private static void assertStatus(int expected, HttpResponse<String> response) {
        assertEquals(expected, response.statusCode(), () -> response.uri() + ": " + response.body());
    }

    /** 构造仅监听回环地址的真实 HTTP 测试容器与可控业务依赖。 */
    @Configuration(proxyBeanMethods = false)
    @EnableWebMvc
    @Import({AuthorizationConfiguration.class, AuthorizationInterceptor.class, AuthenticationController.class,
            IdentityManagementController.class, IdentityController.class, HealthController.class, ApiExceptionHandler.class})
    static class HttpConfiguration {
        /** 创建仅监听回环地址的随机端口 Tomcat 服务。 */
        @Bean TomcatServletWebServerFactory server() {
            var factory = new TomcatServletWebServerFactory(0);
            factory.setAddress(java.net.InetAddress.getLoopbackAddress());
            return factory;
        }
        /** 提供真实 Spring MVC 请求分派器。 */
        @Bean DispatcherServlet dispatcherServlet() { return new DispatcherServlet(); }
        /** 将分派器映射到根路径并在启动时加载。 */
        @Bean ServletRegistrationBean<DispatcherServlet> dispatcherRegistration(DispatcherServlet dispatcher) {
            var registration = new ServletRegistrationBean<>(dispatcher, "/");
            registration.setLoadOnStartup(1);
            return registration;
        }
        /** 提供控制面测试运行身份，用于真实过滤器链。 */
        @Bean RuntimeProperties runtime() { return new RuntimeProperties("control-plane", "test", "test", null, null, null); }
        /** 构造真实请求追踪过滤器及独立指标注册表。 */
        @Bean TraceFilter trace(RuntimeProperties runtime) { return new TraceFilter(runtime, new SimpleMeterRegistry()); }
        /** 构造真实浏览器安全过滤器，限定可信来源并允许测试回环 HTTP。 */
        @Bean BrowserBoundaryFilter browserBoundary(RuntimeProperties runtime, HandlerExceptionResolver handlerExceptionResolver) {
            var properties = new BrowserSecurityProperties(List.of(ORIGIN), true, SERVICE_TOKEN, Path.of("."), "key", "key-id");
            return new BrowserBoundaryFilter(properties, runtime, handlerExceptionResolver);
        }
        /** 提供公开基础接口，验证业务授权不会误保护公开基础路由。 */
        @Bean FoundationTestController foundationTestController() { return new FoundationTestController(); }
        /** 提供可按请求 Cookie 与动作调整的授权测试替身。 */
        @Bean SecurityAccess securityAccess() { return mock(SecurityAccess.class); }
        /** 提供可断言 CSRF、令牌撤销与 Cookie 清理行为的会话替身。 */
        @Bean BrowserSessions browserSessions() { return mock(BrowserSessions.class); }
        /** 提供登录服务替身，避免路由测试触达真实身份存储。 */
        @Bean AuthenticationService authenticationService() { return mock(AuthenticationService.class); }
        /** 提供登录挑战替身，保持公开认证入口可装配。 */
        @Bean LoginNonces loginNonces() { return mock(LoginNonces.class); }
        /** 提供可核对退出副作用的数据库会话撤销替身。 */
        @Bean SessionRevocationService sessionRevocationService() { return mock(SessionRevocationService.class); }
        /** 提供身份业务替身，避免权限接口测试执行实际变更。 */
        @Bean IdentityManagementService identityManagementService() { return mock(IdentityManagementService.class); }
        /** 提供独立就绪状态，支持公开健康路由测试。 */
        @Bean ReadinessState readinessState() { return mock(ReadinessState.class); }
        /** 提供服务发现替身，避免 HTTP 边界测试连接外部注册中心。 */
        @Bean ServiceRegistry serviceRegistry() { return mock(ServiceRegistry.class); }
    }
}
