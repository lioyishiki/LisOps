package io.lisops.foundation.agent;

import java.net.URI;
import java.util.Set;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** 探针内部服务认证和显式回环开发传输配置，禁止公开输出服务令牌。 */
@ConfigurationProperties("lisops.agent")
public record AgentServiceProperties(String serviceToken, boolean internalHttpLoopback) {
    /** 要求符合长度和字符限制的专用内部服务令牌。 */
    public void validate() {
        if (serviceToken == null || !serviceToken.matches("[A-Za-z0-9_-]{32,256}")) {
            throw new IllegalArgumentException("Agent internal service identity is required");
        }
    }

    /** 构造 IPv4 或 IPv6 内部地址，明文模式仅允许显式回环主机。 */
    public URI internalEndpoint(String host, int port, String path) {
        boolean loopback = Set.of("localhost", "127.0.0.1", "::1", "[::1]").contains(host);
        if (internalHttpLoopback && !loopback) throw new IllegalArgumentException("Internal HTTP requires loopback");
        String literal = host.contains(":") && !host.startsWith("[") ? "[" + host + "]" : host;
        return URI.create((internalHttpLoopback ? "http" : "https") + "://" + literal + ":" + port + path);
    }

    /** 固定遮蔽服务令牌，避免属性对象进入日志时泄露秘密。 */
    @Override public String toString() { return "AgentServiceProperties[serviceToken=REDACTED]"; }
}
