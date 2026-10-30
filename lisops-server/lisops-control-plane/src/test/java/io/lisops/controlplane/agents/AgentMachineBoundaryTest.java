package io.lisops.controlplane.agents;

import io.lisops.controlplane.agents.integration.AgentMachineBoundaryFilter;
import io.lisops.foundation.agent.AgentServiceProperties;
import io.lisops.foundation.http.ApiException;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.servlet.ModelAndView;
import static org.assertj.core.api.Assertions.assertThat;

/** 验证探针机器入口的 TLS、回环例外、服务身份与浏览器来源隔离。 */
class AgentMachineBoundaryTest {
    private static final String TOKEN="s".repeat(43);
    /**
     * 验证 TLS 内部请求必须恰有一个正确服务身份，并拒绝浏览器 Origin。
     *
     * @throws Exception 模拟 Servlet 过滤器链或请求、响应读写操作失败
     */
    @Test void secureInternalRequestsRequireExactlyOneServiceIdentityAndRejectBrowserOrigin() throws Exception {
        var allowed=request();allowed.setSecure(true);allowed.addHeader("X-Lisops-Agent-Service-Token",TOKEN);
        assertThat(forwarded(allowed,false)).isEqualTo(1);
        var anonymous=request();anonymous.setSecure(true);assertThat(forwarded(anonymous,false)).isZero();
        var duplicate=request();duplicate.setSecure(true);duplicate.addHeader("X-Lisops-Agent-Service-Token",TOKEN);duplicate.addHeader("X-Lisops-Agent-Service-Token",TOKEN);
        assertThat(forwarded(duplicate,false)).isZero();
        var browser=request();browser.setSecure(true);browser.addHeader("X-Lisops-Agent-Service-Token",TOKEN);browser.addHeader("Origin","https://browser.invalid");
        assertThat(forwarded(browser,false)).isZero();
    }
    /**
     * 验证明文只在显式开启的内部回环路径允许，外部路径和远端地址始终拒绝。
     *
     * @throws Exception 模拟 Servlet 过滤器链或请求、响应读写操作失败
     */
    @Test void plaintextIsLimitedToExplicitLoopbackInternalTransport() throws Exception {
        var loopback=request();loopback.addHeader("X-Lisops-Agent-Service-Token",TOKEN);
        assertThat(forwarded(loopback,false)).isZero();assertThat(forwarded(loopback,true)).isEqualTo(1);
        var remote=request();remote.setRemoteAddr("192.0.2.1");remote.addHeader("X-Lisops-Agent-Service-Token",TOKEN);
        assertThat(forwarded(remote,true)).isZero();
        var edge=request();edge.setRequestURI("/agent/v1/register");assertThat(forwarded(edge,true)).isZero();
    }
    /**
     * 执行机器边界过滤并统计下游调用次数，拒绝时额外核对固定状态码。
     *
     * @param request 由用例控制路径、来源及身份的模拟 Servlet 请求
     * @param loopback 测试是否显式开启仅内部回环地址的明文传输例外
     * @return 实际进入下游过滤器的次数；拒绝请求为 0
     * @throws Exception 模拟 Servlet 过滤器链或请求、响应读写操作失败
     */
    private int forwarded(MockHttpServletRequest request,boolean loopback) throws Exception {
        var filter=new AgentMachineBoundaryFilter(new AgentServiceProperties(TOKEN,loopback),(incoming,response,handler,error)->{
            response.setStatus(((ApiException)error).status().value());return new ModelAndView();
        });
        var count=new AtomicInteger();var response=new MockHttpServletResponse();
        filter.doFilter(request,response,(incoming,outgoing)->count.incrementAndGet());
        if (count.get()==0) assertThat(response.getStatus()).isEqualTo(403);
        return count.get();
    }
    /**
     * 构造具备 JSON 请求体的内部回环注册请求基线。
     *
     * @return 默认 JSON POST、目标为内部注册路径的回环请求
     */
    private MockHttpServletRequest request() {
        var request=new MockHttpServletRequest("POST","/internal/agent/v1/register");request.setRemoteAddr("127.0.0.1");
        request.setContentType("application/json");request.setContent("{}".getBytes(java.nio.charset.StandardCharsets.UTF_8));return request;
    }
}
