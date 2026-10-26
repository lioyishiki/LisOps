package io.lisops.foundation.agent;

import java.net.URI;
import java.util.Set;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 探针内部服务认证和显式回环开发传输配置，禁止公开输出服务令牌。
 *
 * @param serviceToken 外部注入的专用服务令牌，禁止在日志中输出
 * @param internalHttpLoopback 是否显式允许仅回环地址使用内部明文 HTTP
 */
@ConfigurationProperties("lisops.agent")
public record AgentServiceProperties(String serviceToken, boolean internalHttpLoopback) {
    /**
     * 要求符合长度和字符限制的专用内部服务令牌。
     *
     * @throws IllegalArgumentException 专用服务令牌缺失或不满足长度及允许字符要求
     */
    public void validate() {
        if (serviceToken == null || !serviceToken.matches("[A-Za-z0-9_-]{32,256}")) {
            throw new IllegalArgumentException("Agent internal service identity is required");
        }
    }

    /**
     * 构造 IPv4 或 IPv6 内部地址，明文模式仅允许显式回环主机。
     *
     * @param host 目标主机名或 IP 地址，显式明文例外只允许回环地址
     * @param port 目标 TCP 端口，应在 1 到 65535 之间
     * @param path 内部调用使用的受控绝对接口路径
     * @return 按显式回环例外选择 HTTP，否则使用 HTTPS 的内部接口 URI
     * @throws IllegalArgumentException 启用内部明文例外但目标不是回环主机
     */
    public URI internalEndpoint(String host, int port, String path) {
        boolean loopback = Set.of("localhost", "127.0.0.1", "::1", "[::1]").contains(host);
        if (internalHttpLoopback && !loopback) throw new IllegalArgumentException("Internal HTTP requires loopback");
        String literal = host.contains(":") && !host.startsWith("[") ? "[" + host + "]" : host;
        return URI.create((internalHttpLoopback ? "http" : "https") + "://" + literal + ":" + port + path);
    }

    /**
     * 固定遮蔽服务令牌，避免属性对象进入日志时泄露秘密。
     *
     * @return 固定隐藏服务令牌的配置诊断文本
     */
    @Override public String toString() { return "AgentServiceProperties[serviceToken=REDACTED]"; }
}
