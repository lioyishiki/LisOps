package io.lisops.controlplane.audit;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.lisops.controlplane.audit.controller.AuditController;
import io.lisops.controlplane.audit.dto.AuditEvent;
import io.lisops.controlplane.audit.service.impl.AuditQueryServiceImpl;
import io.lisops.controlplane.identity.configuration.AuthorizationConfiguration;
import io.lisops.controlplane.identity.integration.AuthorizationInterceptor;
import io.lisops.controlplane.identity.repository.IdentityRepository;
import io.lisops.controlplane.identity.service.impl.AccessAudit;
import io.lisops.controlplane.identity.service.impl.SecurityAccessImpl;
import io.lisops.foundation.config.RuntimeProperties;
import io.lisops.foundation.http.ApiExceptionHandler;
import io.lisops.foundation.http.TraceFilter;
import io.lisops.foundation.observability.TracePropagation;
import io.lisops.foundation.observability.TracingConfiguration;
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
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 经真实 HTTP 路由验证审计导出的授权、分页、脱敏投影与响应头。 */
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

    /** 启动仅回环监听的真实 Servlet 路由，并取得可控认证与数据库依赖。 */
    @BeforeAll void startRealHttpRouting() {
        context = new AnnotationConfigServletWebServerApplicationContext(HttpConfiguration.class);
        base = URI.create("http://127.0.0.1:" + context.getWebServer().getPort());
        jdbc = context.getBean(JdbcTemplate.class);
        identities = context.getBean(IdentityRepository.class);
        sessions = context.getBean(BrowserSessions.class);
    }

    /** 关闭测试 HTTP 上下文和监听端口。 */
    @AfterAll void stopListener() { if (context != null) context.close(); }

    /**
     * 重置模拟依赖，建立有审计读取权限的会话及可追踪事件行。
     *
     * @throws Exception 模拟数据库行准备或真实 HTTP 审计请求执行失败
     */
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

    /**
     * 验证导出使用安全下载头、当前页边界和白名单字段，不泄露密码标记或摘要。
     *
     * @throws Exception 模拟数据库行准备或真实 HTTP 审计请求执行失败
     */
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

    /**
     * 验证列表与导出共享同一默认分页及响应内容。
     *
     * @throws Exception 模拟数据库行准备或真实 HTTP 审计请求执行失败
     */
    @Test void exportAndListShareTheSameValidatedDefaultPage() throws Exception {
        HttpResponse<String> listed = get("/api/v1/audit-events", SESSION_TOKEN);
        HttpResponse<String> exported = get("/api/v1/audit-events/export", SESSION_TOKEN);
        assertEquals(200, exported.statusCode(), exported::body);
        JsonNode listing = json.readTree(listed.body()).get("data");
        assertEquals(listing, json.readTree(exported.body()).get("data"));
        assertEquals(1, listing.get("page").asInt());
        assertEquals(20, listing.get("size").asInt());
    }

    /**
     * 验证有会话但无审计动作的请求被拒绝且不触达数据库。
     *
     * @throws Exception 模拟数据库行准备或真实 HTTP 审计请求执行失败
     */
    @Test void authenticatedUserWithoutAuditActionCannotExportOrReadDatabase() throws Exception {
        when(identities.permissions(USER)).thenReturn(Set.of("host:read"));
        HttpResponse<String> denied = get("/api/v1/audit-events/export", SESSION_TOKEN);
        assertEquals(403, denied.statusCode(), denied::body);
        assertEquals("FORBIDDEN", json.readTree(denied.body()).get("code").asText());
        assertTrue(denied.headers().firstValue("Content-Disposition").isEmpty());
        verifyNoInteractions(jdbc);
        verify(context.getBean(AccessAudit.class)).denied(USER, "audit:read", "action");
    }

    /**
     * 验证匿名导出在数据库读取前返回未认证。
     *
     * @throws Exception 模拟数据库行准备或真实 HTTP 审计请求执行失败
     */
    @Test void anonymousRequestCannotExportOrReadDatabase() throws Exception {
        HttpResponse<String> denied = get("/api/v1/audit-events/export", null);
        assertEquals(401, denied.statusCode(), denied::body);
        verifyNoInteractions(jdbc);
    }

    /**
     * 逐项验证畸形过滤值在 SQL 执行前被转换为参数错误。
     *
     * @param filter 当前参数化用例覆盖的分页或过滤查询字符串
     * @throws Exception 模拟数据库行准备或真实 HTTP 审计请求执行失败
     */
    @ParameterizedTest
    @ValueSource(strings = {"page=0", "page=100001", "page=2147483648", "page=text", "size=0", "size=101",
            "size=-1", "traceId=ABCDEF", "action=host%3Aupdate%27", "action=", "outcome=success", "actorId=invalid"})
    void malformedFiltersNeverReachDatabase(String filter) throws Exception {
        HttpResponse<String> rejected = get("/api/v1/audit-events/export?" + filter, SESSION_TOKEN);
        assertEquals(400, rejected.statusCode(), rejected::body);
        assertEquals("INVALID_ARGUMENT", json.readTree(rejected.body()).get("code").asText());
        verifyNoInteractions(jdbc);
    }

    /**
     * 验证允许的最小与最大分页边界均被接受。
     *
     * @param filter 当前参数化用例覆盖的分页或过滤查询字符串
     * @throws Exception 模拟数据库行准备或真实 HTTP 审计请求执行失败
     */
    @ParameterizedTest
    @ValueSource(strings = {"page=1&size=1", "page=100000&size=100"})
    void inclusivePaginationBoundsRemainAccepted(String filter) throws Exception {
        HttpResponse<String> exported = get("/api/v1/audit-events/export?" + filter, SESSION_TOKEN);
        assertEquals(200, exported.statusCode(), exported::body);
    }

    /**
     * 验证超出结果范围的空页仍保留总数与请求分页信息。
     *
     * @throws Exception 模拟数据库行准备或真实 HTTP 审计请求执行失败
     */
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

    /** 捕获 SQL 与绑定参数，核对白名单投影、组合过滤和分页上限。 */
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

    /**
     * 构造含敏感标记的数据库事件行，检查映射不会公开内部摘要。
     *
     * @return 包含公开字段与敏感标记的可控审计数据库行
     * @throws Exception 模拟数据库行准备或真实 HTTP 审计请求执行失败
     */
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

    /**
     * 构造具备内部服务身份及可选会话 Cookie 的真实 GET 请求。
     *
     * @param path 相对于测试 HTTP 服务的请求路径及可选查询字符串
     * @param token 测试请求携带的会话令牌；null 表示匿名请求
     * @return 真实测试 HTTP 服务返回的状态、响应头和文本响应体
     * @throws Exception 模拟数据库行准备或真实 HTTP 审计请求执行失败
     */
    private HttpResponse<String> get(String path, String token) throws Exception {
        var request = HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(5))
                .header("X-Lisops-Service-Token", SERVICE_TOKEN);
        if (token != null) request.header("Cookie", "lisops_local_session=" + token);
        return client.send(request.GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    /**
     * 提取 JSON 对象字段集合，用于精确检查公开契约。
     *
     * @param object 需要提取字段名集合的 JSON 对象
     * @return 输入 JSON 对象的完整字段名集合；空对象对应空集合
     */
    private static Set<String> fields(JsonNode object) {
        Set<String> names = new HashSet<>();
        object.fieldNames().forEachRemaining(names::add);
        return names;
    }

    /** 构造仅监听回环地址的真实 HTTP 测试容器与可控业务依赖。 */
    @Configuration(proxyBeanMethods = false)
    @EnableWebMvc
    @Import({AuditController.class, AuditQueryServiceImpl.class, AuthorizationConfiguration.class,
            AuthorizationInterceptor.class, SecurityAccessImpl.class, ApiExceptionHandler.class, TracingConfiguration.class, TracePropagation.class})
    static class HttpConfiguration {
        /**
         * 创建仅监听回环地址的随机端口 Tomcat 测试服务。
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
         * 将真实分派器挂载根路径并要求启动时初始化。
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
         * 提供控制面测试运行身份，隔离测试路由与运行环境。
         *
         * @return 角色为 control-plane 的隔离测试运行配置
         */
        @Bean RuntimeProperties runtime() { return new RuntimeProperties("control-plane", "test", "test", null, null, null); }
        /**
         * 注册真实追踪过滤器，验证经过完整请求链的导出行为。
         *
         * @param runtime 当前组件角色、环境与监听地址等运行配置
         * @param tracing 与生产相同的 SDK 传播边界
         * @return 使用独立指标注册表的真实请求追踪过滤器
         */
        @Bean TraceFilter trace(RuntimeProperties runtime, TracePropagation tracing) { return new TraceFilter(runtime, new SimpleMeterRegistry(), tracing); }
        /**
         * 启用真实浏览器边界校验，并显式允许本地测试回环传输。
         *
         * @param runtime 当前组件角色、环境与监听地址等运行配置
         * @param resolver 将 HTTP 安全边界错误转换为统一响应的解析器
         * @return 限制可信来源、服务身份且允许测试回环 HTTP 的安全过滤器
         */
        @Bean BrowserBoundaryFilter browserBoundary(RuntimeProperties runtime, HandlerExceptionResolver resolver) {
            var properties = new BrowserSecurityProperties(List.of("http://localhost:5173"), true, SERVICE_TOKEN,
                    Path.of("."), "key", "key-id");
            return new BrowserBoundaryFilter(properties, runtime, resolver);
        }
        /**
         * 提供可捕获查询语句和参数的模拟 JDBC 边界。
         *
         * @return 用于捕获查询 SQL 与参数的模拟 JDBC 边界
         */
        @Bean JdbcTemplate jdbcTemplate() { return mock(JdbcTemplate.class); }
        /**
         * 提供可逐用例调整的数据库认证权威替身。
         *
         * @return 可控制账户和权限权威的测试仓储替身
         */
        @Bean IdentityRepository identityRepository() { return mock(IdentityRepository.class); }
        /**
         * 提供可验证 Cookie 读取与会话行为的测试替身。
         *
         * @return 供测试使用的会话组件
         */
        @Bean BrowserSessions browserSessions() { return mock(BrowserSessions.class); }
        /**
         * 提供可断言权限拒绝审计调用的测试替身。
         *
         * @return 可断言权限拒绝记录行为的审计替身
         */
        @Bean AccessAudit accessAudit() { return mock(AccessAudit.class); }
        /**
         * 为真实授权链提供 UTC 时钟。
         *
         * @return 供业务时间判断使用的时钟
         */
        @Bean Clock clock() { return Clock.systemUTC(); }
        /**
         * 提供当前恢复代际，供授权链核对会话归属。
         *
         * @return 提供当前恢复代际的可控权威替身
         */
        @Bean TrustedRecovery trustedRecovery() {
            var recovery = mock(TrustedRecovery.class);
            when(recovery.current()).thenReturn(new TrustedRecovery.Current("current", 1));
            return recovery;
        }
    }
}
