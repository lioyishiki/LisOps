package io.lisops.agentgateway.http;

import static org.junit.jupiter.api.Assertions.*;
import io.lisops.foundation.agent.AgentServiceProperties;
import io.lisops.foundation.http.ApiException;
import java.io.IOException;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/** 验证机器入口的 TLS、规范路径、唯一服务身份和流式请求体限制。 */
class AgentBoundaryFilterTest {
    private static final String SERVICE_TOKEN = "A".repeat(43);

    /**
     * 验证外部入口拒绝明文与查询串，仅放行满足 TLS 的机器请求。
     *
     * @throws Exception 过滤链调用或测试正文读取失败
     */
    @Test void machineEdgeNeverAcceptsHttpOrUrlCredentials() throws Exception {
        var filter = filter();
        var plain = request("/agent/v1/connect", false);
        assertRejected(filter, plain);
        var queried = request("/agent/v1/connect", true); queried.setQueryString("credential=secret");
        assertRejected(filter, queried);
        var valid = request("/agent/v1/connect", true);
        var accepted = new AtomicBoolean();
        filter.doFilter(valid, new MockHttpServletResponse(), (incoming, outgoing) -> accepted.set(true));
        assertTrue(accepted.get());
    }

    /**
     * 验证路径别名和浏览器来源均不能进入探针机器通道。
     *
     * @throws Exception 过滤链调用或测试正文读取失败
     */
    @Test void nonCanonicalPathsAndBrowserOriginsAreRejected() throws Exception {
        for (String path : new String[]{"/agent/v1;/connect", "/agent/v1//connect", "/agent/v1/%63onnect", "/agent/v1/../connect"})
            assertRejected(filter(), request(path, true));
        var browser = request("/agent/v1/connect", true); browser.addHeader("Origin", "https://console.example.test");
        assertRejected(filter(), browser);
    }

    /**
     * 验证内部回环例外仍需唯一服务身份，并拒绝超限正文。
     *
     * @throws Exception 过滤链调用或测试正文读取失败
     */
    @Test void internalLoopbackRequiresExactlyOneServiceIdentityAndBoundsBody() throws Exception {
        var absent = request("/internal/agent/v1/probe", false); assertRejected(filter(), absent);
        var duplicate = request("/internal/agent/v1/probe", false);
        duplicate.addHeader("X-Lisops-Agent-Service-Token", SERVICE_TOKEN);
        duplicate.addHeader("X-Lisops-Agent-Service-Token", SERVICE_TOKEN);
        assertRejected(filter(), duplicate);
        var remote = request("/internal/agent/v1/probe", false); remote.setRemoteAddr("192.0.2.1");
        remote.addHeader("X-Lisops-Agent-Service-Token", SERVICE_TOKEN); assertRejected(filter(), remote);
        var oversized = request("/internal/agent/v1/probe", false);
        oversized.addHeader("X-Lisops-Agent-Service-Token", SERVICE_TOKEN); oversized.setContent(new byte[8193]);
        assertThrows(IOException.class, () -> filter().doFilter(oversized, new MockHttpServletResponse(),
                (incoming, outgoing) -> incoming.getInputStream().readAllBytes()));
    }

    /**
     * 验证 Servlet 上下文前缀不能绕过内部身份或外部 TLS 检查。
     *
     * @throws Exception 过滤链调用或测试正文读取失败
     */
    @Test void contextPathCannotBypassMachineIdentityOrTls() throws Exception {
        var absent = request("/lisops/internal/agent/v1/probe/local", true);
        absent.setContextPath("/lisops");
        assertRejected(filter(), absent);
        var allowed = request("/lisops/internal/agent/v1/probe/local", true);
        allowed.setContextPath("/lisops");
        allowed.addHeader("X-Lisops-Agent-Service-Token", SERVICE_TOKEN);
        var accepted = new AtomicBoolean();
        filter().doFilter(allowed, new MockHttpServletResponse(), (incoming, outgoing) -> accepted.set(true));
        assertTrue(accepted.get());
        var plainEdge = request("/lisops/agent/v1/connect", false);
        plainEdge.setContextPath("/lisops");
        assertRejected(filter(), plainEdge);
    }

    /**
     * 断言过滤器拒绝请求且未调用后续业务链。
     *
     * @param filter 待验证的机器身份过滤器
     * @param request 用于重现路径、头或请求体边界的模拟请求
     * @throws Exception 过滤链调用或测试正文读取失败
     */
    private static void assertRejected(AgentBoundaryFilter filter, MockHttpServletRequest request) throws Exception {
        var response = new MockHttpServletResponse(); var accepted = new AtomicBoolean();
        filter.doFilter(request, response, (incoming, outgoing) -> accepted.set(true));
        assertFalse(accepted.get()); assertEquals(403, response.getStatus());
    }
    /**
     * 创建仅启用回环例外的过滤器夹具，并把业务异常映射到响应状态。
     *
     * @return 允许显式回环 HTTP 且使用独立服务令牌的机器过滤器夹具
     */
    private static AgentBoundaryFilter filter() {
        return new AgentBoundaryFilter(new AgentServiceProperties(SERVICE_TOKEN, true), (request, response, handler, failure) -> {
            response.setStatus(((ApiException) failure).status().value()); return null;
        });
    }
    /**
     * 构造指定路径及安全状态的回环机器请求夹具。
     *
     * @param path 待验证的机器接口路径，可包含故意构造的别名
     * @param secure 夹具请求是否由 Servlet 标记为实际安全连接
     * @return 按指定路径和安全状态构造的回环 POST 请求夹具
     */
    private static MockHttpServletRequest request(String path, boolean secure) {
        var request = new MockHttpServletRequest("POST", path); request.setSecure(secure); request.setRemoteAddr("127.0.0.1");
        return request;
    }
}
