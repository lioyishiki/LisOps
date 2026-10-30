package io.lisops.controlplane.audit.integration;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.lisops.contracts.EntityId;
import io.lisops.controlplane.audit.dto.AuditTypes;
import io.lisops.controlplane.audit.repository.AuditRepository;
import io.lisops.controlplane.audit.service.HostOperationChangeWriter;
import jakarta.servlet.FilterChain;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/** 覆盖真实过滤链的主体、写路由、未读请求体和结果边界，防止伪造成功变更。 */
class HostOperationFailureFilterTest {
    private final EntityId actor=EntityId.parse("9007199254742008");
    private final EntityId host=EntityId.parse("9007199254742009");
    private final AuditRepository repository=mock(AuditRepository.class);
    private final HostOperationChangeWriter changes=mock(HostOperationChangeWriter.class);
    private final HostOperationFailureFilter filter=new HostOperationFailureFilter(new HostOperationFailureTargets(repository,new ObjectMapper()),changes);

    /**
     * 先认证后拒绝的资产修改保存DENIED，原文不会进入类型化事实。
     *
     * @throws Exception 执行 Servlet 过滤链或读取合成请求正文失败
     */
    @Test void deniedHostWriteKeepsAuthenticatedActorAndActualTarget() throws Exception {
        var request=request("PUT","/api/v1/hosts/"+host,"{\"password\":\"synthetic-only\"}");
        filter.doFilter(request,new MockHttpServletResponse(),failure(403));
        verify(changes).failed(new AuditTypes.FailedChange(actor,host,"host:update","DENIED"));
        verifyNoInteractions(repository);
    }

    /**
     * 动作权限拦截未读取正文时，仍能有界识别规则实际指向的hostId。
     *
     * @throws Exception 执行 Servlet 过滤链或读取合成请求正文失败
     */
    @Test void actionRejectionBeforeBodyBindingStillIdentifiesRuleHost() throws Exception {
        var request=request("POST","/api/v1/alert-rules","{\"hostId\":\""+host+"\",\"token\":\"synthetic-only\"}");
        filter.doFilter(request,new MockHttpServletResponse(),failure(403));
        verify(changes).failed(new AuditTypes.FailedChange(actor,host,"alert-rule:create","DENIED"));
    }

    /**
     * 乐观锁和事务失败只记FAILURE，不能因已有主机而假记成功。
     *
     * @throws Exception 执行 Servlet 过滤链或读取合成请求正文失败
     */
    @Test void failedRegistrationRemainsFailure() throws Exception {
        var request=request("POST","/api/v1/hosts/"+host+"/metrics/registrations","{}");
        filter.doFilter(request,new MockHttpServletResponse(),failure(409));
        verify(changes).failed(new AuditTypes.FailedChange(actor,host,"metric-dimension:register","FAILURE"));
    }

    /**
     * 未认证、成功及只读失败都没有配置变更失败事实。
     *
     * @throws Exception 执行 Servlet 过滤链或读取合成请求正文失败
     */
    @Test void anonymousSuccessfulAndReadonlyRequestsDoNotCreateChanges() throws Exception {
        var anonymous=new MockHttpServletRequest("DELETE","/api/v1/hosts/"+host);
        filter.doFilter(anonymous,new MockHttpServletResponse(),(request,response)->((MockHttpServletResponse)response).setStatus(403));
        filter.doFilter(request("PUT","/api/v1/hosts/"+host,"{}"),new MockHttpServletResponse(),failure(200));
        filter.doFilter(request("POST","/api/v1/hosts/"+host+"/metrics/query","{}"),new MockHttpServletResponse(),failure(503));
        verifyNoInteractions(changes);
    }

    /**
     * 空白、null和重复hostId不产生不可信目标或过滤器异常。
     *
     * @throws Exception 执行 Servlet 过滤链或读取合成请求正文失败
     */
    @Test void malformedRuleBodiesCannotFabricateHostChanges() throws Exception {
        for (String body:new String[]{" ","null","{\"hostId\":\""+host+"\",\"hostId\":\""+actor+"\"}"})
            filter.doFilter(request("POST","/api/v1/alert-rules",body),new MockHttpServletResponse(),failure(400));
        verifyNoInteractions(changes);
    }

    /**
     * 实体上界、非规范格式和数值 JSON 都不能被失败追踪误认成真实主机。
     *
     * @throws Exception 执行 Servlet 过滤链或读取合成请求正文失败
     */
    @Test void invalidDecimalIdentitiesCannotFabricateHostChanges() throws Exception {
        for (String invalid : new String[]{"0", "01", "9223372036854775808", "11111111-1111-4111-8111-111111111111"}) {
            filter.doFilter(request("PUT", "/api/v1/hosts/" + invalid, "{}"), new MockHttpServletResponse(), failure(400));
            filter.doFilter(request("POST", "/api/v1/alert-rules", "{\"hostId\":\"" + invalid + "\"}"), new MockHttpServletResponse(), failure(400));
        }
        filter.doFilter(request("POST", "/api/v1/alert-rules", "{\"hostId\":" + host + "}"), new MockHttpServletResponse(), failure(400));
        verifyNoInteractions(changes);
    }

    /**
     * 完整正文仍按原样交给控制器消费，失败追踪不会提前取走JSON。
     *
     * @throws Exception 执行 Servlet 过滤链或读取合成请求正文失败
     */
    @Test void cachingDoesNotChangeControllerBody() throws Exception {
        String body="{\"hostId\":\""+host+"\"}";
        var response=new MockHttpServletResponse();
        filter.doFilter(request("POST","/api/v1/alert-rules",body),response,(request,outgoing)->{
            assertEquals(body,new String(request.getInputStream().readAllBytes(),StandardCharsets.UTF_8));
            request.setAttribute("lisops.auditActor",actor); ((MockHttpServletResponse)outgoing).setStatus(409);
        });
        verify(changes).failed(any(AuditTypes.FailedChange.class));
    }

    /**
     * 构造不含真实秘密的完整JSON请求。
     * @param method 请求方法
     * @param path 明确测试路由
     * @param body 合成JSON正文
     * @return 尚未经过过滤链的请求
     */
    private static MockHttpServletRequest request(String method,String path,String body) {
        var request=new MockHttpServletRequest(method,path);
        request.setContentType("application/json"); request.setContent(body.getBytes(StandardCharsets.UTF_8));
        return request;
    }

    /**
     * 在下游模拟已经核验的主体和统一错误响应。
     * @param status 下游最终响应状态
     * @return 仅用于测试的过滤链
     */
    private FilterChain failure(int status) {
        return (request,response)->{ request.setAttribute("lisops.auditActor",actor); ((MockHttpServletResponse)response).setStatus(status); };
    }
}
