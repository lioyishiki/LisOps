package io.lisops.foundation.security;

import cn.dev33.satoken.stp.StpLogic;
import io.lisops.foundation.http.ApiException;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.time.Clock;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseCookie;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnExpression("'${lisops.role}' == 'control-plane' or '${lisops.role}' == 'api-gateway'")
public class BrowserSessions {
    private static final DefaultRedisScript<Long> CREATE = new DefaultRedisScript<>(
            "redis.call('HSET',KEYS[1],'userId',ARGV[1],'generation',ARGV[2],'authVersion',ARGV[3],"
                    + "'absolute',ARGV[4],'lastActive',ARGV[5],'sessionId',ARGV[6],'csrf',ARGV[7]);"
                    + "redis.call('EXPIRE',KEYS[1],1800); return 1", Long.class);
    private static final DefaultRedisScript<List> LOAD = new DefaultRedisScript<>(
            "local a=redis.call('HGET',KEYS[1],'absolute'); if not a then return {} end;"
                    + "local t=tonumber(ARGV[1]); local p=tonumber(redis.call('HGET',KEYS[1],'lastActive'));"
                    + "if t>=tonumber(a) or t-p>=1800 then redis.call('DEL',KEYS[1]); return {} end;"
                    + "redis.call('HSET',KEYS[1],'lastActive',ARGV[1]); redis.call('EXPIRE',KEYS[1],math.min(1800,tonumber(a)-t));"
                    + "return redis.call('HMGET',KEYS[1],'userId','generation','authVersion','absolute','sessionId','csrf')", List.class);
    private final SecurityRedis redis;
    private final StpLogic logic;
    private final BrowserSecurityProperties properties;
    private final Clock clock;

    public BrowserSessions(SecurityRedis redis, StpLogic logic, BrowserSecurityProperties properties, ObjectProvider<Clock> clock) {
        this.redis = redis; this.logic = logic; this.properties = properties; this.clock = clock.getIfAvailable(Clock::systemUTC);
    }

    public record Subject(UUID userId, String generation, long authenticationVersion, long absoluteExpiry, String sessionId, String csrfDigest) {}
    public record Issued(String token, String csrfToken, UUID sessionId) {
        @Override public String toString() { return "Issued[REDACTED]"; }
    }

    public Issued issue(UUID userId, String generation, long authenticationVersion) {
        String token = SecuritySecrets.randomToken();
        UUID sessionId = UUID.randomUUID();
        String csrf = SecuritySecrets.csrfToken(token, sessionId.toString());
        long now = clock.instant().getEpochSecond();
        logic.saveTokenToIdMapping(token, userId.toString(), 1800);
        redis.eval(CREATE, List.of(key(token)), userId.toString(), generation, Long.toString(authenticationVersion),
                Long.toString(now + 28800), Long.toString(now), sessionId.toString(), SecuritySecrets.sha256(csrf));
        return new Issued(token, csrf, sessionId);
    }

    public Subject subject(String token) {
        if (token == null || !token.matches("[A-Za-z0-9_-]{43}")) throw anonymous();
        long now = clock.instant().getEpochSecond();
        List<?> fields = redis.eval(LOAD, List.of(key(token)), Long.toString(now));
        if (fields == null || fields.size() != 6) throw anonymous();
        Object loginId = logic.getLoginIdByToken(token);
        if (loginId == null || !fields.getFirst().equals(loginId.toString())) throw anonymous();
        long expires = Long.parseLong(fields.get(3).toString());
        logic.getSaTokenDao().updateTimeout(logic.splicingKeyTokenValue(token), Math.min(1800, expires - now));
        return new Subject(UUID.fromString(fields.getFirst().toString()), fields.get(1).toString(),
                Long.parseLong(fields.get(2).toString()), expires, fields.get(4).toString(), fields.get(5).toString());
    }

    public String csrfToken(String token) { return SecuritySecrets.csrfToken(token, subject(token).sessionId()); }

    public void requireCsrf(HttpServletRequest request) {
        Subject subject = subject(token(request));
        String submitted = request.getHeader("X-CSRF-Token");
        if (submitted == null || submitted.length() > 128
                || !SecuritySecrets.equal(subject.csrfDigest(), SecuritySecrets.sha256(submitted))) {
            throw new ApiException("CSRF_REJECTED", "请求安全校验失败", HttpStatus.FORBIDDEN);
        }
    }

    public void revoke(String token) { logic.deleteTokenToIdMapping(token); redis.delete(key(token)); }
    public String token(HttpServletRequest request) { return cookie(request, properties.sessionCookie()); }
    public static String cookie(HttpServletRequest request, String name) {
        Cookie[] cookies = request.getCookies();
        if (cookies == null) return null;
        String selected = null;
        for (Cookie cookie : cookies) {
            if (!cookie.getName().equals(name)) continue;
            if (selected != null) throw anonymous();
            selected = cookie.getValue();
        }
        return selected;
    }

    public void writeSessionCookie(HttpServletResponse response, String token) { writeCookie(response, properties.sessionCookie(), token, 28800); }
    public void clearSessionCookie(HttpServletResponse response) { writeCookie(response, properties.sessionCookie(), "", 0); }
    public void writeNonceCookie(HttpServletResponse response, String token) { writeCookie(response, properties.nonceCookie(), token, 300); }
    public void clearNonceCookie(HttpServletResponse response) { writeCookie(response, properties.nonceCookie(), "", 0); }
    private void writeCookie(HttpServletResponse response, String name, String token, long lifetime) {
        response.addHeader(HttpHeaders.SET_COOKIE, ResponseCookie.from(name, token).path("/").httpOnly(true)
                .secure(properties.secureCookie()).sameSite("Lax").maxAge(lifetime).build().toString());
    }
    private static String key(String token) { return "session:" + SecuritySecrets.sha256(token); }
    public static ApiException anonymous() { return new ApiException("UNAUTHENTICATED", "请先登录", HttpStatus.UNAUTHORIZED); }
}
