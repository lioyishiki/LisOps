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

/** 以 Redis 和 Sa-Token 共享浏览器会话，执行空闲、绝对期限和 CSRF 校验。 */
@Component
@ConditionalOnExpression("'${lisops.role}' == 'control-plane' or '${lisops.role}' == 'api-gateway'")
public class BrowserSessions {
    private static final DefaultRedisScript<Long> CREATE = new DefaultRedisScript<>(
            "redis.call('HSET',KEYS[1],'userId',ARGV[1],'generation',ARGV[2],'authVersion',ARGV[3],"
                    + "'absolute',ARGV[4],'lastActive',ARGV[5],'sessionId',ARGV[6],'csrf',ARGV[7]);"
                    + "redis.call('EXPIRE',KEYS[1],1800); return 1", Long.class);
    // 空闲检查、活动时间更新和 TTL 裁剪原子执行，续期始终不能超过八小时绝对期限。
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

    /** 注入共享 Redis、Sa-Token 逻辑、安全配置及可替换时钟，统一会话时间判断。 */
    public BrowserSessions(SecurityRedis redis, StpLogic logic, BrowserSecurityProperties properties, ObjectProvider<Clock> clock) {
        this.redis = redis; this.logic = logic; this.properties = properties; this.clock = clock.getIfAvailable(Clock::systemUTC);
    }

    /** 通过共享会话校验后的主体，包含恢复世代、认证版本、绝对期限和 CSRF 摘要。 */
    public record Subject(UUID userId, String generation, long authenticationVersion, long absoluteExpiry, String sessionId, String csrfDigest) {}
    /** 只在会话签发时返回的令牌、CSRF 值和会话标识，禁止直接记录。 */
    public record Issued(String token, String csrfToken, UUID sessionId) {
        /** 遮蔽全部签发材料，防止会话令牌经对象日志泄露。 */
        @Override public String toString() { return "Issued[REDACTED]"; }
    }

    /** 创建随机会话及绑定 CSRF 标识，同时保存框架映射与仅摘要寻址的会话状态。 */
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

    /** 加载并续期未过期会话，验证 Sa-Token 映射一致且续期不超过绝对期限。 */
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

    /** 在确认会话有效后派生与当前会话标识绑定的 CSRF 值。 */
    public String csrfToken(String token) { return SecuritySecrets.csrfToken(token, subject(token).sessionId()); }

    /** 验证请求提交的 CSRF 令牌摘要，不允许仅凭 Cookie 发起受保护修改。 */
    public void requireCsrf(HttpServletRequest request) {
        Subject subject = subject(token(request));
        String submitted = request.getHeader("X-CSRF-Token");
        if (submitted == null || submitted.length() > 128
                || !SecuritySecrets.equal(subject.csrfDigest(), SecuritySecrets.sha256(submitted))) {
            throw new ApiException("CSRF_REJECTED", "请求安全校验失败", HttpStatus.FORBIDDEN);
        }
    }

    /** 删除 Sa-Token 映射及 Redis 会话，使其它实例立即共享登出结果。 */
    public void revoke(String token) { logic.deleteTokenToIdMapping(token); redis.delete(key(token)); }
    /** 从配置指定的会话 Cookie 读取令牌，不接受自定义身份头替代。 */
    public String token(HttpServletRequest request) { return cookie(request, properties.sessionCookie()); }
    /** 读取唯一的指定 Cookie；同名多值因存在歧义而拒绝。 */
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

    /** 写入具有八小时客户端期限的会话 Cookie，服务端另行约束空闲期限。 */
    public void writeSessionCookie(HttpServletResponse response, String token) { writeCookie(response, properties.sessionCookie(), token, 28800); }
    /** 通过零存活期覆盖会话 Cookie，清除客户端登录状态。 */
    public void clearSessionCookie(HttpServletResponse response) { writeCookie(response, properties.sessionCookie(), "", 0); }
    /** 写入五分钟预登录 Cookie，隔离尚未认证的登录流程。 */
    public void writeNonceCookie(HttpServletResponse response, String token) { writeCookie(response, properties.nonceCookie(), token, 300); }
    /** 清除已消费或失效的预登录 Cookie。 */
    public void clearNonceCookie(HttpServletResponse response) { writeCookie(response, properties.nonceCookie(), "", 0); }
    /** 统一设置根路径、HttpOnly、SameSite 和按环境选择的 Secure 属性。 */
    private void writeCookie(HttpServletResponse response, String name, String token, long lifetime) {
        response.addHeader(HttpHeaders.SET_COOKIE, ResponseCookie.from(name, token).path("/").httpOnly(true)
                .secure(properties.secureCookie()).sameSite("Lax").maxAge(lifetime).build().toString());
    }
    /** 以令牌摘要构造会话逻辑键，不在 Redis 键中保存原始令牌。 */
    private static String key(String token) { return "session:" + SecuritySecrets.sha256(token); }
    /** 创建统一未登录错误，不透露会话缺失、过期或撤销的具体状态。 */
    public static ApiException anonymous() { return new ApiException("UNAUTHENTICATED", "请先登录", HttpStatus.UNAUTHORIZED); }
}
