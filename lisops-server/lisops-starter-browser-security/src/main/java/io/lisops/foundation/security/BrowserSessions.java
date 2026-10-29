package io.lisops.foundation.security;

import cn.dev33.satoken.stp.StpLogic;
import io.lisops.contracts.EntityId;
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

    /**
     * 注入共享 Redis、Sa-Token 逻辑、安全配置及可替换时钟，统一会话时间判断。
     *
     * @param redis 共享认证状态的环境隔离 Redis 客户端
     * @param logic 使用平台限制配置和共享 DAO 的 Sa-Token 登录逻辑
     * @param properties 精确来源、Cookie 策略及外部可信恢复配置
     * @param clock 可选时钟提供者；未提供时使用 UTC 系统时钟
     */
    public BrowserSessions(SecurityRedis redis, StpLogic logic, BrowserSecurityProperties properties, ObjectProvider<Clock> clock) {
        this.redis = redis; this.logic = logic; this.properties = properties; this.clock = clock.getIfAvailable(Clock::systemUTC);
    }

    /**
     * 通过共享会话校验后的主体，包含恢复世代、认证版本、绝对期限和 CSRF 摘要。
     *
     * @param userId 已认证用户的数据库唯一标识
     * @param generation 当前可信恢复世代的规范 URL 安全编码
     * @param authenticationVersion 签发会话时的用户认证版本，用于后续失效校验
     * @param absoluteExpiry 会话绝对到期时间，采用 Unix 秒且不因活动续期而延后
     * @param sessionId 用于标识当前会话并参与 CSRF 派生的唯一值
     * @param csrfDigest 会话 CSRF 令牌的 SHA-256 摘要
     */
    public record Subject(EntityId userId, String generation, long authenticationVersion, long absoluteExpiry, String sessionId, String csrfDigest) {}
    /**
     * 只在会话签发时返回的令牌、CSRF 值和会话标识，禁止直接记录。
     *
     * @param token 本次签发的 43 字符 URL 安全会话令牌，仅用于发送给客户端
     * @param csrfToken 与会话绑定、由浏览器提交以验证修改来源的 CSRF 令牌
     * @param sessionId 用于标识当前会话并参与 CSRF 派生的唯一值
     */
    public record Issued(String token, String csrfToken, UUID sessionId) {
        /**
         * 遮蔽全部签发材料，防止会话令牌经对象日志泄露。
         *
         * @return 固定隐藏全部签发材料的文本，不包含令牌或会话标识
         */
        @Override public String toString() { return "Issued[REDACTED]"; }
    }

    /**
     * 创建随机会话及绑定 CSRF 标识，同时保存框架映射与仅摘要寻址的会话状态。
     *
     * @param userId 已认证用户的数据库唯一标识
     * @param generation 当前可信恢复世代的规范 URL 安全编码
     * @param authenticationVersion 签发会话时的用户认证版本，用于后续失效校验
     * @return 本次签发的原始会话令牌、CSRF 值及 UUID，会话材料不得记录或缓存公开
     */
    public Issued issue(EntityId userId, String generation, long authenticationVersion) {
        String token = SecuritySecrets.randomToken();
        UUID sessionId = UUID.randomUUID();
        String csrf = SecuritySecrets.csrfToken(token, sessionId.toString());
        long now = clock.instant().getEpochSecond();
        logic.saveTokenToIdMapping(token, userId.toString(), 1800);
        redis.eval(CREATE, List.of(key(token)), userId.toString(), generation, Long.toString(authenticationVersion),
                Long.toString(now + 28800), Long.toString(now), sessionId.toString(), SecuritySecrets.sha256(csrf));
        return new Issued(token, csrf, sessionId);
    }

    /**
     * 加载并续期未过期会话，验证 Sa-Token 映射一致且续期不超过绝对期限。
     *
     * @param token 待验证的会话令牌，缺失或不是 43 字符 URL 安全编码时按未登录拒绝
     * @return 通过空闲、绝对期限及 Sa-Token 映射一致性检查的会话主体
     * @throws ApiException 会话缺失、格式非法、已到期或与 Sa-Token 映射不一致
     */
    public Subject subject(String token) {
        if (token == null || !token.matches("[A-Za-z0-9_-]{43}")) throw anonymous();
        long now = clock.instant().getEpochSecond();
        List<?> fields = redis.eval(LOAD, List.of(key(token)), Long.toString(now));
        if (fields == null || fields.size() != 6) throw anonymous();
        Object loginId = logic.getLoginIdByToken(token);
        if (loginId == null || !fields.getFirst().equals(loginId.toString())) throw anonymous();
        long expires = Long.parseLong(fields.get(3).toString());
        logic.getSaTokenDao().updateTimeout(logic.splicingKeyTokenValue(token), Math.min(1800, expires - now));
        try {
            return new Subject(EntityId.parse(fields.getFirst().toString()), fields.get(1).toString(),
                    Long.parseLong(fields.get(2).toString()), expires, fields.get(4).toString(), fields.get(5).toString());
        } catch (IllegalArgumentException invalid) { throw anonymous(); }
    }

    /**
     * 在确认会话有效后派生与当前会话标识绑定的 CSRF 值。
     *
     * @param token 需要先通过主体校验的会话令牌，用于派生本会话 CSRF 值
     * @return 与有效会话的当前 sessionId 绑定的 URL 安全 CSRF 文本
     */
    public String csrfToken(String token) { return SecuritySecrets.csrfToken(token, subject(token).sessionId()); }

    /**
     * 验证请求提交的 CSRF 令牌摘要，不允许仅凭 Cookie 发起受保护修改。
     *
     * @param request 需要由当前边界验证的原始 Servlet 请求
     * @throws ApiException 当前会话无效，或提交的 CSRF 值缺失、超长及摘要不匹配
     */
    public void requireCsrf(HttpServletRequest request) {
        Subject subject = subject(token(request));
        String submitted = request.getHeader("X-CSRF-Token");
        if (submitted == null || submitted.length() > 128
                || !SecuritySecrets.equal(subject.csrfDigest(), SecuritySecrets.sha256(submitted))) {
            throw new ApiException("CSRF_REJECTED", "请求安全校验失败", HttpStatus.FORBIDDEN);
        }
    }

    /**
     * 删除 Sa-Token 映射及 Redis 会话，使其它实例立即共享登出结果。
     *
     * @param token 需要同时撤销框架映射及共享状态的原始会话令牌
     */
    public void revoke(String token) { logic.deleteTokenToIdMapping(token); redis.delete(key(token)); }
    /**
     * 从配置指定的会话 Cookie 读取令牌，不接受自定义身份头替代。
     *
     * @param request 需要由当前边界验证的原始 Servlet 请求
     * @return 唯一会话 Cookie 的原始令牌，未携带该 Cookie 时为 null
     */
    public String token(HttpServletRequest request) { return cookie(request, properties.sessionCookie()); }
    /**
     * 读取唯一的指定 Cookie；同名多值因存在歧义而拒绝。
     *
     * @param request 需要由当前边界验证的原始 Servlet 请求
     * @param name 应读取的精确 Cookie 名；同名重复项会被拒绝
     * @return 唯一同名 Cookie 值；没有该 Cookie 时为 null，重复同名项以异常拒绝
     * @throws ApiException 请求携带多个同名 Cookie，身份来源有歧义
     */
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

    /**
     * 写入具有八小时客户端期限的会话 Cookie，服务端另行约束空闲期限。
     *
     * @param response 写入状态、Cookie 或安全响应头的 Servlet 响应
     * @param token 本次签发并需写入会话 Cookie 的原始令牌
     */
    public void writeSessionCookie(HttpServletResponse response, String token) { writeCookie(response, properties.sessionCookie(), token, 28800); }
    /**
     * 通过零存活期覆盖会话 Cookie，清除客户端登录状态。
     *
     * @param response 写入状态、Cookie 或安全响应头的 Servlet 响应
     */
    public void clearSessionCookie(HttpServletResponse response) { writeCookie(response, properties.sessionCookie(), "", 0); }
    /**
     * 写入五分钟预登录 Cookie，隔离尚未认证的登录流程。
     *
     * @param response 写入状态、Cookie 或安全响应头的 Servlet 响应
     * @param token 本次预登录流程签发并需写入短期 Cookie 的随机令牌
     */
    public void writeNonceCookie(HttpServletResponse response, String token) { writeCookie(response, properties.nonceCookie(), token, 300); }
    /**
     * 清除已消费或失效的预登录 Cookie。
     *
     * @param response 写入状态、Cookie 或安全响应头的 Servlet 响应
     */
    public void clearNonceCookie(HttpServletResponse response) { writeCookie(response, properties.nonceCookie(), "", 0); }
    /**
     * 统一设置根路径、HttpOnly、SameSite 和按环境选择的 Secure 属性。
     *
     * @param response 写入状态、Cookie 或安全响应头的 Servlet 响应
     * @param name 会话或预登录 Cookie 的环境专属名称
     * @param token 需要写入 Cookie 的令牌值；清除 Cookie 时传空字符串
     * @param lifetime 客户端 Cookie 存活秒数，零表示立即清除
     */
    private void writeCookie(HttpServletResponse response, String name, String token, long lifetime) {
        response.addHeader(HttpHeaders.SET_COOKIE, ResponseCookie.from(name, token).path("/").httpOnly(true)
                .secure(properties.secureCookie()).sameSite("Lax").maxAge(lifetime).build().toString());
    }
    /**
     * 以令牌摘要构造会话逻辑键，不在 Redis 键中保存原始令牌。
     *
     * @param token 仅用于计算摘要键的原始会话令牌，不保存其明文
     * @return 固定 session: 前缀与令牌摘要组成的逻辑键，不含原始令牌
     */
    private static String key(String token) { return "session:" + SecuritySecrets.sha256(token); }
    /**
     * 创建统一未登录错误，不透露会话缺失、过期或撤销的具体状态。
     *
     * @return 固定 UNAUTHENTICATED 未登录异常，尚未抛出
     */
    public static ApiException anonymous() { return new ApiException("UNAUTHENTICATED", "请先登录", HttpStatus.UNAUTHORIZED); }
}
