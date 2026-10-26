package io.lisops.controlplane.audit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.lisops.controlplane.identity.AccessAudit;
import io.lisops.controlplane.identity.AuthorizationConfiguration;
import io.lisops.controlplane.identity.AuthorizationInterceptor;
import io.lisops.controlplane.identity.IdentityRepository;
import io.lisops.controlplane.identity.SecurityAccess;
import io.lisops.foundation.config.RuntimeProperties;
import io.lisops.foundation.http.ApiExceptionHandler;
import io.lisops.foundation.http.TraceFilter;
import io.lisops.foundation.security.BrowserBoundaryFilter;
import io.lisops.foundation.security.BrowserSecurityProperties;
import io.lisops.foundation.security.BrowserSessions;
import io.lisops.foundation.security.TrustedRecovery;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.web.embedded.tomcat.TomcatServletWebServerFactory;
import org.springframework.boot.web.servlet.ServletRegistrationBean;
import org.springframework.boot.web.servlet.context.AnnotationConfigServletWebServerApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.web.servlet.DispatcherServlet;
import org.springframework.web.servlet.HandlerExceptionResolver;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AuditExportHttpTest {
    private static final String SERVICE_TOKEN = "s".repeat(32);
    private static final String SESSION_TOKEN = "t".repeat(43);
    private static final String TRACE_ID = "a".repeat(32);
    private static final String SECRET_MARKER = "SYNTHETIC_NEVER_EXPORTED_SECRET";
    private static final UUID USER = UUID.fromString("00000000-0000-0000-0000-000000000111");
    private static final UUID EVENT = UUID.fromString("00000000-0000-0000-0000-000000000222");
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final ObjectMapper json = new ObjectMapper();
    private AnnotationConfigServletWebServerApplicationContext context;
    private URI base;
    private JdbcTemplate jdbc;
    private IdentityRepository identities;
    private BrowserSessions sessions;

    @BeforeAll void startRealHttpRouting() {
        context = new AnnotationConfigServletWebServerApplicationContext(HttpConfiguration.class);
        base = URI.create("http://127.0.0.1:" + context.getWebServer().getPort());
        jdbc = context.getBean(JdbcTemplate.class);
        identities = context.getBean(IdentityRepository.class);
        sessions = context.getBean(BrowserSessions.class);
    }

    @AfterAll void stopListener() { if (context != null) context.close(); }

    @BeforeEach void configureIdentityAndDatabaseBoundary() throws Exception {
        reset(jdbc, identities, sessions, context.getBean(AccessAudit.class));
        when(sessions.token(any())).thenAnswer(call -> BrowserSessions.cookie(call.getArgument(0), "lisops_local_session"));
        when(sessions.subject(any())).thenAnswer(call -> {
            if (!SESSION_TOKEN.equals(call.getArgument(0))) throw BrowserSessions.anonymous();
            return new BrowserSessions.Subject(USER, "current", 0, Long.MAX_VALUE, EVENT.toString(), "digest");
        });
        when(identities.account(USER)).thenReturn(new IdentityRepository.Account(USER, "auditor", SECRET_MARKER,
                true, 0, 0, "current", 0, null));
        when(identities.sessionActive(any(), any())).thenReturn(true);
        when(identities.permissions(USER)).thenReturn(Set.of("audit:read"));
        when(jdbc.queryForObject(anyString(), eq(Long.class), any(Object[].class))).thenReturn(201L);
        ResultSet row = eventRow();
        when(jdbc.query(anyString(), org.mockito.ArgumentMatchers.<RowMapper<AuditEvent>>any(), any(Object[].class)))
                .thenAnswer(call -> List.of(call.<RowMapper<AuditEvent>>getArgument(1).mapRow(row, 0)));
    }

    @Test void currentPageDownloadHasSafeHeadersAndOnlyWhitelistedEventFields() throws Exception {
        HttpResponse<String> download = get("/api/v1/audit-events/export?page=2&size=1&traceId=" + TRACE_ID
                + "&action=host%3Aupdate&outcome=SUCCESS&actorId=" + USER, SESSION_TOKEN);
        assertEquals(200, download.statusCode(), download::body);
        assertTrue(download.headers().firstValue("Content-Type").orElseThrow().startsWith("application/json"));
        assertEquals("attachment; filename=\"lisops-audit-events.json\"", download.headers().firstValue("Content-Disposition").orElseThrow());
        assertEquals("no-store", download.headers().firstValue("Cache-Control").orElseThrow());
        assertEquals("nosniff", download.headers().firstValue("X-Content-Type-Options").orElseThrow());
        JsonNode payload = json.readTree(download.body()).get("data");
        assertEquals(Set.of("items", "total", "page", "size"), fields(payload));
        assertEquals(201, payload.get("total").asLong());
        assertEquals(2, payload.get("page").asInt());
        assertEquals(1, payload.get("size").asInt());
        assertEquals(1, payload.get("items").size());
        JsonNode event = payload.get("items").get(0);
        assertEquals(Set.of("id", "occurredAt", "actorId", "action", "target", "outcome", "traceId", "requestId"), fields(event));
        assertEquals(EVENT.toString(), event.get("id").asText());
        assertEquals(USER.toString(), event.get("actorId").asText());
        assertFalse(download.body().contains(SECRET_MARKER));
        assertFalse(download.body().contains("event_hash"));
        assertFilteredBoundedProjection();
    }

    @Test void exportAndListShareTheSameValidatedDefaultPage() throws Exception {
        HttpResponse<String> listed = get("/api/v1/audit-events", SESSION_TOKEN);
        HttpResponse<String> exported = get("/api/v1/audit-events/export", SESSION_TOKEN);
        assertEquals(200, exported.statusCode(), exported::body);
        JsonNode listing = json.readTree(listed.body()).get("data");
        assertEquals(listing, json.readTree(exported.body()).get("data"));
        assertEquals(1, listing.get("page").asInt());
        assertEquals(20, listing.get("size").asInt());
    }

    @Test void authenticatedUserWithoutAuditActionCannotExportOrReadDatabase() throws Exception {
        when(identities.permissions(USER)).thenReturn(Set.of("host:read"));
        HttpResponse<String> denied = get("/api/v1/audit-events/export", SESSION_TOKEN);
        assertEquals(403, denied.statusCode(), denied::body);
        assertEquals("FORBIDDEN", json.readTree(denied.body()).get("code").asText());
        assertTrue(denied.headers().firstValue("Content-Disposition").isEmpty());
        verifyNoInteractions(jdbc);
        verify(context.getBean(AccessAudit.class)).denied(USER, "audit:read", "action");
    }

    @Test void anonymousRequestCannotExportOrReadDatabase() throws Exception {
        HttpResponse<String> denied = get("/api/v1/audit-events/export", null);
        assertEquals(401, denied.statusCode(), denied::body);
        verifyNoInteractions(jdbc);
    }

    @ParameterizedTest
    @ValueSource(strings = {"page=0", "page=100001", "page=2147483648", "page=text", "size=0", "size=101",
            "size=-1", "traceId=ABCDEF", "action=host%3Aupdate%27", "action=", "outcome=success", "actorId=invalid"})
    void malformedFiltersNeverReachDatabase(String filter) throws Exception {
        HttpResponse<String> rejected = get("/api/v1/audit-events/export?" + filter, SESSION_TOKEN);
        assertEquals(400, rejected.statusCode(), rejected::body);
        assertEquals("INVALID_ARGUMENT", json.readTree(rejected.body()).get("code").asText());
        verifyNoInteractions(jdbc);
    }

    @ParameterizedTest
    @ValueSource(strings = {"page=1&size=1", "page=100000&size=100"})
    void inclusivePaginationBoundsRemainAccepted(String filter) throws Exception {
        HttpResponse<String> exported = get("/api/v1/audit-events/export?" + filter, SESSION_TOKEN);
        assertEquals(200, exported.statusCode(), exported::body);
    }

    @Test void emptyRequestedPageRetainsTotalAndRangeMetadata() throws Exception {
        when(jdbc.query(anyString(), org.mockito.ArgumentMatchers.<RowMapper<AuditEvent>>any(), any(Object[].class)))
                .thenReturn(List.of());
        HttpResponse<String> exported = get("/api/v1/audit-events/export?page=4&size=100", SESSION_TOKEN);
        assertEquals(200, exported.statusCode(), exported::body);
        JsonNode payload = json.readTree(exported.body()).get("data");
        assertEquals(0, payload.get("items").size());
        assertEquals(201, payload.get("total").asLong());
        assertEquals(4, payload.get("page").asInt());
        assertEquals(100, payload.get("size").asInt());
    }

    private void assertFilteredBoundedProjection() {
        var sql = ArgumentCaptor.forClass(String.class);
        var parameters = ArgumentCaptor.forClass(Object[].class);
        verify(jdbc).query(sql.capture(), org.mockito.ArgumentMatchers.<RowMapper<AuditEvent>>any(), parameters.capture());
        assertEquals("SELECT id,occurred_at,actor_id,action,target,outcome,trace_id,request_id FROM audit_events"
                + " WHERE trace_id=? AND action=? AND outcome=? AND actor_id=? ORDER BY occurred_at DESC,id LIMIT ? OFFSET ?", sql.getValue());
        assertArrayEquals(new Object[] {TRACE_ID, "host:update", "SUCCESS", USER.toString(), 1, 1}, parameters.getValue());
        verify(jdbc).queryForObject(eq("SELECT count(*) FROM audit_events WHERE trace_id=? AND action=? AND outcome=? AND actor_id=?"),
                eq(Long.class), eq(new Object[] {TRACE_ID, "host:update", "SUCCESS", USER.toString()}));
    }

    private static ResultSet eventRow() throws Exception {
        ResultSet row = mock(ResultSet.class);
        when(row.getObject("id", UUID.class)).thenReturn(EVENT);
        when(row.getTimestamp("occurred_at")).thenReturn(Timestamp.from(Instant.parse("2026-01-01T00:00:00Z")));
        when(row.getString("actor_id")).thenReturn(USER.toString());
        when(row.getString("action")).thenReturn("host:update");
        when(row.getString("target")).thenReturn("host/asset-1");
        when(row.getString("outcome")).thenReturn("SUCCESS");
        when(row.getString("trace_id")).thenReturn(TRACE_ID);
        when(row.getString("request_id")).thenReturn("audit-source-request");
        when(row.getString("event_hash")).thenReturn(SECRET_MARKER);
        return row;
    }

    private HttpResponse<String> get(String path, String token) throws Exception {
        var request = HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(5))
                .header("X-Lisops-Service-Token", SERVICE_TOKEN);
        if (token != null) request.header("Cookie", "lisops_local_session=" + token);
        return client.send(request.GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private static Set<String> fields(JsonNode object) {
        Set<String> names = new HashSet<>();
        object.fieldNames().forEachRemaining(names::add);
        return names;
    }

    @Configuration(proxyBeanMethods = false)
    @EnableWebMvc
    @Import({AuditController.class, AuditQueryService.class, AuthorizationConfiguration.class,
            AuthorizationInterceptor.class, SecurityAccess.class, ApiExceptionHandler.class})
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
        @Bean BrowserBoundaryFilter browserBoundary(RuntimeProperties runtime, HandlerExceptionResolver resolver) {
            var properties = new BrowserSecurityProperties(List.of("http://localhost:5173"), true, SERVICE_TOKEN,
                    Path.of("."), "key", "key-id");
            return new BrowserBoundaryFilter(properties, runtime, resolver);
        }
        @Bean JdbcTemplate jdbcTemplate() { return mock(JdbcTemplate.class); }
        @Bean IdentityRepository identityRepository() { return mock(IdentityRepository.class); }
        @Bean BrowserSessions browserSessions() { return mock(BrowserSessions.class); }
        @Bean AccessAudit accessAudit() { return mock(AccessAudit.class); }
        @Bean Clock clock() { return Clock.systemUTC(); }
        @Bean TrustedRecovery trustedRecovery() {
            var recovery = mock(TrustedRecovery.class);
            when(recovery.current()).thenReturn(new TrustedRecovery.Current("current", 1));
            return recovery;
        }
    }
}
