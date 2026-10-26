package io.lisops.controlplane.identity;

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
    /** 注入 Redis、Cookie 会话和安全配置，绑定一次性登录挑战。 */
    public LoginNonces(SecurityRedis redis, BrowserSessions sessions, BrowserSecurityProperties properties) {
        this.redis = redis; this.sessions = sessions; this.properties = properties;
    }
    /** 携带一次性登录挑战，避免默认文本输出暴露随机材料。 */
    public record Challenge(String nonce) { /** 仅输出安全标识与脱敏占位，避免秘密被默认日志或调试文本泄露。 */ @Override public String toString() { return "Challenge[REDACTED]"; } }
    /** 创建五分钟一次性挑战，Redis 只存挑战与浏览器绑定值的摘要。 */
    public Challenge issue(HttpServletResponse response) {
        String binding = SecuritySecrets.randomToken();
        String nonce = SecuritySecrets.randomToken();
        redis.put("prelogin:" + SecuritySecrets.sha256(binding), SecuritySecrets.sha256(nonce), 300);
        sessions.writeNonceCookie(response, binding);
        return new Challenge(nonce);
    }
    /** 清理挑战 Cookie 并原子比对后删除挑战，格式错误或重放均拒绝登录。 */
    public void consume(String nonce, HttpServletRequest request, HttpServletResponse response) {
        String binding = BrowserSessions.cookie(request, properties.nonceCookie());
        sessions.clearNonceCookie(response);
        if (binding == null || !binding.matches("[A-Za-z0-9_-]{43}") || nonce == null || !nonce.matches("[A-Za-z0-9_-]{43}")
                || !Long.valueOf(1).equals(redis.eval(CONSUME, List.of("prelogin:" + SecuritySecrets.sha256(binding)), SecuritySecrets.sha256(nonce)))) {
            throw new ApiException("LOGIN_CSRF_REJECTED", "请求安全校验失败", HttpStatus.FORBIDDEN);
        }
    }
}
