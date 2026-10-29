package io.lisops.controlplane.identity.integration;

import io.lisops.foundation.http.ApiException;
import io.lisops.foundation.security.BrowserSecurityProperties;
import io.lisops.foundation.security.BrowserSessions;
import io.lisops.foundation.security.SecurityRedis;
import io.lisops.foundation.security.SecuritySecrets;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.List;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/** 以一次性随机挑战绑定浏览器登录，防止跨站登录与重放。 */
@Component
public class LoginNonces {
    private static final DefaultRedisScript<Long> CONSUME = new DefaultRedisScript<>(
            "if redis.call('GET',KEYS[1])~=ARGV[1] then return 0 end; redis.call('DEL',KEYS[1]); return 1", Long.class);
    private final SecurityRedis redis;
    private final BrowserSessions sessions;
    private final BrowserSecurityProperties properties;
    /**
     * 注入 Redis、Cookie 会话和安全配置，绑定一次性登录挑战。
     *
     * @param redis 使用当前运行环境命名空间的 Redis 安全存储
     * @param sessions 处理 Redis 会话、Cookie 和 CSRF 校验的组件
     * @param properties 可信来源、Cookie 及签名恢复权威配置
     */
    public LoginNonces(SecurityRedis redis, BrowserSessions sessions, BrowserSecurityProperties properties) {
        this.redis = redis; this.sessions = sessions; this.properties = properties;
    }
    /**
     * 携带一次性登录挑战，避免默认文本输出暴露随机材料。
     *
     * @param nonce 本次探测或登录使用的一次性随机挑战
     */
    public record Challenge(String nonce) {
        /**
         * 仅输出安全标识与脱敏占位，避免秘密被默认日志或调试文本泄露。
         *
         * @return 仅含安全标识或固定脱敏占位的文本，不包含凭据、密码或令牌
         */
        @Override public String toString() { return "Challenge[REDACTED]"; } }
    /**
     * 创建五分钟一次性挑战，Redis 只存挑战与浏览器绑定值的摘要。
     *
     * @param response 当前 Servlet 响应，用于写入 Cookie、安全响应头或错误状态
     * @return 本次新生成且与浏览器 Cookie 绑定的一次性登录挑战
     */
    public Challenge issue(HttpServletResponse response) {
        String binding = SecuritySecrets.randomToken();
        String nonce = SecuritySecrets.randomToken();
        redis.put("prelogin:" + SecuritySecrets.sha256(binding), SecuritySecrets.sha256(nonce), 300);
        sessions.writeNonceCookie(response, binding);
        return new Challenge(nonce);
    }
    /**
     * 清理挑战 Cookie 并原子比对后删除挑战，格式错误或重放均拒绝登录。
     *
     * @param nonce 本次探测或登录使用的一次性随机挑战
     * @param request 当前 Servlet 请求，用于读取路径、身份和浏览器证明
     * @param response 当前 Servlet 响应，用于写入 Cookie、安全响应头或错误状态
     * @throws ApiException 浏览器绑定值或挑战格式无效、挑战不匹配、已消费或过期
     */
    public void consume(String nonce, HttpServletRequest request, HttpServletResponse response) {
        String binding = BrowserSessions.cookie(request, properties.nonceCookie());
        sessions.clearNonceCookie(response);
        if (binding == null || !binding.matches("[A-Za-z0-9_-]{43}") || nonce == null || !nonce.matches("[A-Za-z0-9_-]{43}")
                || !Long.valueOf(1).equals(redis.eval(CONSUME, List.of("prelogin:" + SecuritySecrets.sha256(binding)), SecuritySecrets.sha256(nonce)))) {
            throw new ApiException("LOGIN_CSRF_REJECTED", "请求安全校验失败", HttpStatus.FORBIDDEN);
        }
    }
}
