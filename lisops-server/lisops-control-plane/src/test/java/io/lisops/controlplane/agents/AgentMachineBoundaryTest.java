package io.lisops.controlplane.agents;

import static org.assertj.core.api.Assertions.assertThat;

import io.lisops.foundation.agent.AgentServiceProperties;
import io.lisops.foundation.http.ApiException;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.servlet.ModelAndView;

class AgentMachineBoundaryTest {
    private static final String TOKEN="s".repeat(43);
    @Test void secureInternalRequestsRequireExactlyOneServiceIdentityAndRejectBrowserOrigin() throws Exception {
        var allowed=request();allowed.setSecure(true);allowed.addHeader("X-Lisops-Agent-Service-Token",TOKEN);
        assertThat(forwarded(allowed,false)).isEqualTo(1);
        var anonymous=request();anonymous.setSecure(true);assertThat(forwarded(anonymous,false)).isZero();
        var duplicate=request();duplicate.setSecure(true);duplicate.addHeader("X-Lisops-Agent-Service-Token",TOKEN);duplicate.addHeader("X-Lisops-Agent-Service-Token",TOKEN);
        assertThat(forwarded(duplicate,false)).isZero();
        var browser=request();browser.setSecure(true);browser.addHeader("X-Lisops-Agent-Service-Token",TOKEN);browser.addHeader("Origin","https://browser.invalid");
        assertThat(forwarded(browser,false)).isZero();
    }
    @Test void plaintextIsLimitedToExplicitLoopbackInternalTransport() throws Exception {
        var loopback=request();loopback.addHeader("X-Lisops-Agent-Service-Token",TOKEN);
        assertThat(forwarded(loopback,false)).isZero();assertThat(forwarded(loopback,true)).isEqualTo(1);
        var remote=request();remote.setRemoteAddr("192.0.2.1");remote.addHeader("X-Lisops-Agent-Service-Token",TOKEN);
        assertThat(forwarded(remote,true)).isZero();
        var edge=request();edge.setRequestURI("/agent/v1/register");assertThat(forwarded(edge,true)).isZero();
    }
    private int forwarded(MockHttpServletRequest request,boolean loopback) throws Exception {
        var filter=new AgentMachineBoundaryFilter(new AgentServiceProperties(TOKEN,loopback),(incoming,response,handler,error)->{
            response.setStatus(((ApiException)error).status().value());return new ModelAndView();
        });
        var count=new AtomicInteger();var response=new MockHttpServletResponse();
        filter.doFilter(request,response,(incoming,outgoing)->count.incrementAndGet());
        if (count.get()==0) assertThat(response.getStatus()).isEqualTo(403);
        return count.get();
    }
    private MockHttpServletRequest request() {
        var request=new MockHttpServletRequest("POST","/internal/agent/v1/register");request.setRemoteAddr("127.0.0.1");
        request.setContentType("application/json");request.setContent("{}".getBytes(java.nio.charset.StandardCharsets.UTF_8));return request;
    }
}
