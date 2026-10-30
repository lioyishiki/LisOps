package io.lisops.foundation.security;

import static org.junit.jupiter.api.Assertions.*;
import io.lisops.foundation.http.ApiException;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

/** 验证规范路径分类在 Servlet 上下文和路径别名场景保持一致。 */
class ApiRequestPathTest {
    /** 验证矩阵参数、编码、反斜杠、重斜杠和点段在 API 前缀判断前被拒绝。 */
    @Test void routingAliasesAreRejectedBeforeCheckingTheApiPrefix() {
        // 边界覆盖：矩阵参数、编码分隔符与文本、反斜杠、重复斜杠、当前目录及父目录段。
        for (String path : List.of("/api/v1;x/permissions", "/api/v1/permissions;x", "/api/v1%3Bx/permissions",
                "/api/%76%31/permissions", "/api\\v1/permissions", "/api//v1/permissions", "/api/./v1/permissions",
                "/api/x/../v1/permissions", "/api/v1/.", "/api/v1/..")) {
            var request = new MockHttpServletRequest("GET", path);
            assertEquals(403, assertThrows(ApiException.class, () -> ApiRequestPath.canonical(request), path).status().value());
        }
    }

    /** 验证去除上下文后 API 分类准确，且相似版本前缀不能误匹配。 */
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
