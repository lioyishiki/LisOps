package io.lisops.controlplane.identity.integration;

import io.lisops.controlplane.identity.controller.IdentityManagementController;
import io.lisops.controlplane.identity.service.IdentityManagementService;
import io.lisops.controlplane.identity.service.SecurityAccess;
import io.lisops.foundation.http.ApiException;
import io.lisops.foundation.security.BrowserSessions;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerMapping;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 验证独立授权拦截器同样拒绝路径别名与路由不一致请求。 */
class AuthorizationInterceptorTest {
    /**
     * 验证即使缺少浏览器过滤器，授权拦截器仍拒绝编码或矩阵路径别名。
     *
     * @throws Exception 模拟 MVC 请求或拦截器调用失败
     */
    @Test void mappedApiStillRejectsAliasesIfTheBrowserFilterIsAbsent() throws Exception {
        var access = mock(SecurityAccess.class);
        var sessions = mock(BrowserSessions.class);
        var interceptor = new AuthorizationInterceptor(access, sessions);
        var controller = new IdentityManagementController(mock(IdentityManagementService.class));
        var handler = new HandlerMethod(controller, IdentityManagementController.class.getMethod("permissions"));
        for (String path : List.of("/api/v1;x/permissions", "/api/%76%31/permissions", "/api/./v1/permissions")) {
            var request = new MockHttpServletRequest("GET", path);
            assertEquals(403, assertThrows(ApiException.class,
                    () -> interceptor.preHandle(request, new MockHttpServletResponse(), handler)).status().value());
        }
        verifyNoInteractions(access, sessions);
    }

    /**
     * 验证原始非 API 路径不能转发伪装成已匹配的业务 API。
     *
     * @throws Exception 模拟 MVC 请求或拦截器调用失败
     */
    @Test void mappedApiCannotHideBehindANonApiOriginalRequestPath() throws Exception {
        var access = mock(SecurityAccess.class);
        var sessions = mock(BrowserSessions.class);
        var interceptor = new AuthorizationInterceptor(access, sessions);
        var controller = new IdentityManagementController(mock(IdentityManagementService.class));
        var handler = new HandlerMethod(controller, IdentityManagementController.class.getMethod("permissions"));
        var request = new MockHttpServletRequest("GET", "/forwarder");
        request.setAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE, "/api/v1/permissions");
        assertEquals(403, assertThrows(ApiException.class,
                () -> interceptor.preHandle(request, new MockHttpServletResponse(), handler)).status().value());
        verifyNoInteractions(access, sessions);
    }
}
