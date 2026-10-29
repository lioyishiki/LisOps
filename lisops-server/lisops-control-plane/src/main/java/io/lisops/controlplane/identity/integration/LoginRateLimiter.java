package io.lisops.controlplane.identity.integration;

import io.lisops.foundation.http.ApiException;
import io.lisops.foundation.security.SecurityRedis;
import io.lisops.foundation.security.SecuritySecrets;
import java.util.List;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/** 用 Redis 原子预留同时约束账户与来源的并发登录尝试。 */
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
    /**
     * 注入带环境命名空间的 Redis，以原子脚本维护双维度限流。
     *
     * @param redis 使用当前运行环境命名空间的 Redis 安全存储
     */
    public LoginRateLimiter(SecurityRedis redis) { this.redis = redis; }
    /**
     * 同时为账户和来源原子预留尝试名额，将在途请求计入五次上限。
     *
     * @param username 符合平台账户编码约束的用户名
     * @param source 登录请求来源，用于独立的来源维度限流
     * @return 本次已原子预留的账户与来源限流键列表
     * @throws ApiException 账户或来源维度的失败与在途请求已达到允许上限
     */
    public List<String> reserve(String username, String source) {
        List<String> keys = List.of("login-limit:account:" + SecuritySecrets.sha256(username),
                "login-limit:source:" + SecuritySecrets.sha256(source));
        if (!Long.valueOf(1).equals(redis.eval(RESERVE, keys))) {
            throw new ApiException("AUTH_RATE_LIMITED", "登录请求过于频繁，请稍后重试", HttpStatus.TOO_MANY_REQUESTS);
        }
        return keys;
    }
    /**
     * 结束预留并增加失败计数，防止并发请求绕过失败窗口。
     *
     * @param reservation 已原子预留名额的账户与来源限流键列表
     */
    public void failed(List<String> reservation) { redis.eval(FINISH, reservation, "failed"); }
    /**
     * 结束成功请求的预留，不增加窗口失败数。
     *
     * @param reservation 已原子预留名额的账户与来源限流键列表
     */
    public void succeeded(List<String> reservation) { redis.eval(FINISH, reservation, "success"); }
}
