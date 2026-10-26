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

    @BeforeAll void startRealTomcatAndSpringRouting() {
        context = new AnnotationConfigServletWebServerApplicationContext(HttpConfiguration.class);
        base = URI.create("http://127.0.0.1:" + context.getWebServer().getPort());
        access = context.getBean(SecurityAccess.class);
        sessions = context.getBean(BrowserSessions.class);
        revocations = context.getBean(SessionRevocationService.class);
    }

    @AfterAll void stopListener() { if (context != null) context.close(); }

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

    @Test void anonymousPermissionsCannotUseAnyServletRoutingAlias() throws Exception {
        assertStatus(401, get("/api/v1/permissions", true, false));
        for (String path : List.of("/api/v1;x/permissions", "/api/v1/permissions;x", "/api/v1%3Bx/permissions",
                "/api/%76%31/permissions", "/api//v1/permissions", "/api/./v1/permissions", "/api/x/../v1/permissions")) {
            clearInvocations(access, sessions);
            assertStatus(403, get(path, true, false));
            verifyNoInteractions(access, sessions);
        }
    }

    @Test void matrixLogoutNeverDispatchesWithMissingOrUntrustedBrowserProofs() throws Exception {
        for (String origin : List.of(ORIGIN, "http://untrusted.invalid", "absent")) {
            for (boolean service : List.of(true, false)) {
                assertStatus(403, post("/api/v1;x/auth/logout", origin, service, true, null));
            }
        }
        assertStatus(403, post("/api/v1/auth/logout;x", ORIGIN, true, true, "csrf"));
        verifyNoInteractions(access, sessions, revocations);
    }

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

    private HttpResponse<String> get(String path, boolean service, boolean authenticated) throws Exception {
        return send(headers(HttpRequest.newBuilder(URI.create(base + path)), service, authenticated).GET());
    }

    private HttpResponse<String> post(String path, String origin, boolean service, boolean authenticated, String csrf) throws Exception {
        var request = headers(HttpRequest.newBuilder(URI.create(base + path)), service, authenticated);
        if (!origin.equals("absent")) request.header("Origin", origin);
        if (csrf != null) request.header("X-CSRF-Token", csrf);
        return send(request.POST(HttpRequest.BodyPublishers.noBody()));
    }

    private static HttpRequest.Builder headers(HttpRequest.Builder request, boolean service, boolean authenticated) {
        if (service) request.header("X-Lisops-Service-Token", SERVICE_TOKEN);
        if (authenticated) request.header("Cookie", "lisops_local_session=" + COOKIE_TOKEN);
        return request;
    }

    private HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
        return client.send(request.timeout(Duration.ofSeconds(5)).build(), HttpResponse.BodyHandlers.ofString());
    }

    private static void assertStatus(int expected, HttpResponse<String> response) {
        assertEquals(expected, response.statusCode(), () -> response.uri() + ": " + response.body());
    }

    @Configuration(proxyBeanMethods = false)
    @EnableWebMvc
    @Import({AuthorizationConfiguration.class, AuthorizationInterceptor.class, AuthenticationController.class,
            IdentityManagementController.class, IdentityController.class, HealthController.class, ApiExceptionHandler.class})
    static class HttpConfiguration {
        @Bean TomcatServletWebServerFactory server() {
            var factory = new TomcatServletWebServerFactory(0);
            factory.setAddress(java.net.InetAddress.getLoopbackAddress());
            return factory;
        }
        @Bean DispatcherServlet dispatcherServlet() { return new DispatcherServlet(); }
        @Bean ServletRegistrationBean<DispatcherServlet> dispatcherRegistration(DispatcherServlet dispatcher) {
            var registration = new ServletRegistrationBean<>(dispatcher, "/");
            registration.setLoadOnStartup(1);
            return registration;
        }
        @Bean RuntimeProperties runtime() { return new RuntimeProperties("control-plane", "test", "test", null, null, null); }
        @Bean TraceFilter trace(RuntimeProperties runtime) { return new TraceFilter(runtime, new SimpleMeterRegistry()); }
        @Bean BrowserBoundaryFilter browserBoundary(RuntimeProperties runtime, HandlerExceptionResolver handlerExceptionResolver) {
            var properties = new BrowserSecurityProperties(List.of(ORIGIN), true, SERVICE_TOKEN, Path.of("."), "key", "key-id");
            return new BrowserBoundaryFilter(properties, runtime, handlerExceptionResolver);
        }
        @Bean FoundationTestController foundationTestController() { return new FoundationTestController(); }
        @Bean SecurityAccess securityAccess() { return mock(SecurityAccess.class); }
        @Bean BrowserSessions browserSessions() { return mock(BrowserSessions.class); }
        @Bean AuthenticationService authenticationService() { return mock(AuthenticationService.class); }
        @Bean LoginNonces loginNonces() { return mock(LoginNonces.class); }
        @Bean SessionRevocationService sessionRevocationService() { return mock(SessionRevocationService.class); }
        @Bean IdentityManagementService identityManagementService() { return mock(IdentityManagementService.class); }
        @Bean ReadinessState readinessState() { return mock(ReadinessState.class); }
        @Bean ServiceRegistry serviceRegistry() { return mock(ServiceRegistry.class); }
    }
}
