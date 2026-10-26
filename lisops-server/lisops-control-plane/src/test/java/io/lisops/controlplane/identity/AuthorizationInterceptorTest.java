package io.lisops.controlplane.identity;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import io.lisops.foundation.http.ApiException;
import io.lisops.foundation.security.BrowserSessions;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerMapping;

class AuthorizationInterceptorTest {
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
