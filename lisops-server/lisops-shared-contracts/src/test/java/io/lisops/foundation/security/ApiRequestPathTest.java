package io.lisops.foundation.security;

import static org.junit.jupiter.api.Assertions.*;
import io.lisops.foundation.http.ApiException;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

class ApiRequestPathTest {
    @Test void routingAliasesAreRejectedBeforeCheckingTheApiPrefix() {
        // Cases: matrix, encoded delimiters and text, backslash, duplicate slash, dot and parent segments.
        for (String path : List.of("/api/v1;x/permissions", "/api/v1/permissions;x", "/api/v1%3Bx/permissions",
                "/api/%76%31/permissions", "/api\\v1/permissions", "/api//v1/permissions", "/api/./v1/permissions",
                "/api/x/../v1/permissions", "/api/v1/.", "/api/v1/..")) {
            var request = new MockHttpServletRequest("GET", path);
            assertEquals(403, assertThrows(ApiException.class, () -> ApiRequestPath.canonical(request), path).status().value());
        }
    }

    @Test void ordinaryPathsAndServletContextHaveTheSameApiClassification() {
        var request = new MockHttpServletRequest("GET", "/lisops/api/v1/permissions");
        request.setContextPath("/lisops");
        assertEquals("/api/v1/permissions", ApiRequestPath.canonical(request));
        assertTrue(ApiRequestPath.isApi(ApiRequestPath.canonical(request)));
        assertTrue(ApiRequestPath.isApi("/api/v1"));
        assertFalse(ApiRequestPath.isApi("/api/v10/permissions"));
        assertFalse(ApiRequestPath.isApi("/foundation/http/validate"));
    }
}
