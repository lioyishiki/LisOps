package io.lisops.foundation.security;

import java.net.URI;
import java.nio.file.Path;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 绑定精确浏览器来源、服务身份及可信恢复公钥配置，明确生产和本地回环边界。
 *
 * @param allowedOrigins 允许携带浏览器凭据的精确来源列表
 * @param localLoopbackHttp 是否启用仅用于回环监听和来源的浏览器明文例外
 * @param serviceToken 外部注入的专用服务令牌，禁止在日志中输出
 * @param recoveryDirectory 外部可信恢复清单及账本所在的绝对目录
 * @param recoveryPublicKey 外部注入的 Ed25519 公钥编码
 * @param recoveryKeyId 允许验证恢复记录的签名公钥标识
 */
@ConfigurationProperties("lisops.security")
public record BrowserSecurityProperties(List<String> allowedOrigins, boolean localLoopbackHttp,
                                        String serviceToken, Path recoveryDirectory,
                                        String recoveryPublicKey, String recoveryKeyId) {
    /** 校验来源、服务令牌及外部恢复目录和公钥标识，拒绝不完整或示例配置。 */
    public void validate() {
        if (allowedOrigins == null || allowedOrigins.isEmpty()) invalid();
        for (String origin : allowedOrigins) validateOrigin(origin);
        if (serviceToken == null || serviceToken.length() < 32 || serviceToken.length() > 256
                || serviceToken.startsWith("<") || serviceToken.toLowerCase(java.util.Locale.ROOT).contains("change")
                || serviceToken.toUpperCase(java.util.Locale.ROOT).contains("SYNTHETIC")) invalid();
        if (recoveryDirectory == null || !recoveryDirectory.isAbsolute()
                || recoveryPublicKey == null || recoveryPublicKey.isBlank()
                || recoveryKeyId == null || !recoveryKeyId.matches("[A-Za-z0-9_.-]{1,64}")) invalid();
    }

    /**
     * 只接受无路径和认证信息的精确来源；本地明文例外只允许回环地址。
     *
     * @param origin 需要检查协议、主机及回环限制的精确浏览器来源
     */
    private void validateOrigin(String origin) {
        URI parsed = URI.create(origin);
        String hostname = parsed.getHost();
        boolean loopback = hostname != null && List.of("localhost", "127.0.0.1", "[::1]").contains(hostname);
        if (parsed.getHost() == null || parsed.getUserInfo() != null || parsed.getQuery() != null
                || parsed.getFragment() != null || (parsed.getPath() != null && !parsed.getPath().isEmpty())
                || localLoopbackHttp && !loopback
                || !("https".equals(parsed.getScheme()) || localLoopbackHttp && loopback && "http".equals(parsed.getScheme()))) invalid();
    }

    /**
     * 按生产或显式本地模式选择会话 Cookie 名，避免安全属性混用。
     *
     * @return 生产为 __Host-lisops_session，本地显式例外为 lisops_local_session
     */
    public String sessionCookie() { return localLoopbackHttp ? "lisops_local_session" : "__Host-lisops_session"; }
    /**
     * 为预登录随机数选择独立 Cookie 名，不与登录会话混用。
     *
     * @return 生产为 __Host-lisops_prelogin，本地显式例外为 lisops_local_prelogin
     */
    public String nonceCookie() { return localLoopbackHttp ? "lisops_local_prelogin" : "__Host-lisops_prelogin"; }
    /**
     * 生产要求 Secure 属性，本地回环开发模式按显式配置例外。
     *
     * @return 生产模式为 true，显式本地回环明文模式为 false
     */
    public boolean secureCookie() { return !localLoopbackHttp; }
    /**
     * 固定遮蔽安全属性中的认证和恢复敏感配置。
     *
     * @return 隐藏安全凭据和恢复材料的固定诊断文本
     */
    @Override public String toString() { return "BrowserSecurityProperties[secrets=REDACTED]"; }
    /**
     * 以不含配置值的错误中止启动，提示所需的浏览器与恢复边界。
     *
     * @throws IllegalArgumentException 始终抛出不包含配置值的安全属性约束错误
     */
    private static void invalid() { throw new IllegalArgumentException("lisops.security requires trusted recovery and precise secure browser configuration"); }
}
