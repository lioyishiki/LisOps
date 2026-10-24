package io.lisops.controlplane.identity;

import io.lisops.foundation.http.ApiException;
import io.lisops.foundation.security.SecurityRedis;
import io.lisops.foundation.security.SecuritySecrets;
import java.util.List;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

@Component
public class LoginRateLimiter {
    private static final DefaultRedisScript<Long> RESERVE = new DefaultRedisScript<>(
            "for _,k in ipairs(KEYS) do local f=tonumber(redis.call('HGET',k,'failed') or '0');"
                    + "local p=tonumber(redis.call('HGET',k,'pending') or '0'); if f+p>=5 then return 0 end end;"
                    + "for _,k in ipairs(KEYS) do redis.call('HINCRBY',k,'pending',1);"
                    + "if redis.call('TTL',k)<0 then redis.call('EXPIRE',k,60) end end; return 1", Long.class);
    private static final DefaultRedisScript<Long> FINISH = new DefaultRedisScript<>(
            "for _,k in ipairs(KEYS) do if redis.call('EXISTS',k)==1 then redis.call('HINCRBY',k,'pending',-1);"
                    + "if ARGV[1]=='failed' then redis.call('HINCRBY',k,'failed',1) end end end; return 1", Long.class);
    private final SecurityRedis redis;
    public LoginRateLimiter(SecurityRedis redis) { this.redis = redis; }
    public List<String> reserve(String username, String source) {
        List<String> keys = List.of("login-limit:account:" + SecuritySecrets.sha256(username),
                "login-limit:source:" + SecuritySecrets.sha256(source));
        if (!Long.valueOf(1).equals(redis.eval(RESERVE, keys))) {
            throw new ApiException("AUTH_RATE_LIMITED", "登录请求过于频繁，请稍后重试", HttpStatus.TOO_MANY_REQUESTS);
        }
        return keys;
    }
    public void failed(List<String> reservation) { redis.eval(FINISH, reservation, "failed"); }
    public void succeeded(List<String> reservation) { redis.eval(FINISH, reservation, "success"); }
}
