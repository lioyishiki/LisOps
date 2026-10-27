package io.lisops.foundation.security;

import static org.junit.jupiter.api.Assertions.*;
import io.lisops.foundation.config.RuntimeProperties;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;

/** 验证精确来源、Cookie 环境隔离及本地明文监听约束。 */
class BrowserSecurityPropertiesTest {
    /** 验证通配来源、生产明文和非回环本地配置均拒绝。 */
    @Test void browserCredentialsNeverPermitWildcardsOrProductionPlainHttp() {
        assertThrows(IllegalArgumentException.class, () -> properties("*", false).validate());
        assertThrows(IllegalArgumentException.class, () -> properties("http://console.example.test", false).validate());
        assertThrows(IllegalArgumentException.class, () -> properties("https://console.example.test", true).validate());
        assertDoesNotThrow(() -> properties("https://console.example.test", false).validate());
        assertDoesNotThrow(() -> properties("http://127.0.0.1:5173", true).validate());
    }
    /** 验证生产会话使用安全前缀，而显式本地模式使用独立 Cookie 名。 */
    @Test void sessionCookiesHaveSeparateProductionAndExplicitLocalNames() {
        assertEquals("__Host-lisops_session", properties("https://console.example.test", false).sessionCookie());
        assertTrue(properties("https://console.example.test", false).secureCookie());
        assertEquals("lisops_local_session", properties("http://localhost:5173", true).sessionCookie());
    }

    /** 验证本地明文例外只允许回环监听地址。 */
    @Test void localHttpCannotBindAPublicOrPrivateNetworkListener() {
        for (String host : List.of("0.0.0.0", "::", "example.test")) {
            var runtime = new RuntimeProperties("control-plane", "test", "test", new RuntimeProperties.Http(host, 8080), null, null);
            assertThrows(IllegalArgumentException.class, () -> new SecurityConfiguration(properties("http://localhost:5173", true), runtime));
        }
        for (String host : List.of("127.0.0.1", "localhost", "::1", "[::1]")) {
            var runtime = new RuntimeProperties("control-plane", "test", "test", new RuntimeProperties.Http(host, 8080), null, null);
            assertDoesNotThrow(() -> new SecurityConfiguration(properties("http://localhost:5173", true), runtime));
        }
    }
    /**
     * 构造指定来源及回环开关的安全配置夹具。
     *
     * @param origin 必须精确匹配允许列表的浏览器来源
     * @param loopback 是否为安全属性夹具启用本地回环明文例外
     * @return 使用指定来源和回环开关、测试恢复目录的浏览器安全配置
     */
    private static BrowserSecurityProperties properties(String origin, boolean loopback) {
        return new BrowserSecurityProperties(List.of(origin), loopback, "x".repeat(32),
                Path.of(System.getProperty("java.io.tmpdir")).toAbsolutePath(), "key", "key-id");
    }
}
