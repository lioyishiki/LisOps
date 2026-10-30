package io.lisops.foundation.security;

import cn.dev33.satoken.session.SaSession;
import cn.dev33.satoken.stp.StpLogic;
import io.lisops.contracts.EntityId;
import io.lisops.foundation.http.ApiException;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.time.Clock;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseCookie;
import org.springframework.stereotype.Component;

/** 由 Sa-Token 统一管理运行会话，仅适配平台身份元数据、Cookie 和 CSRF 合同。 */
@Component
@ConditionalOnExpression("'${lisops.role}' == 'control-plane' or '${lisops.role}' == 'api-gateway'")
public class BrowserSessions {
    static final long IDLE_TIMEOUT_SECONDS = 1800;
    static final long ABSOLUTE_TIMEOUT_SECONDS = 28800;
    private static final Pattern BROWSER_TOKEN = Pattern.compile("[A-Za-z0-9_-]{43}");
    private final StpLogic logic;
    private final BrowserSecurityProperties properties;
    private final Clock clock;

    /**
     * 注入官方会话逻辑、安全配置及业务时钟，不再维护平行的 Redis 会话记录。
     *
     * @param logic 使用平台限制配置和共享 DAO 的 Sa-Token 登录逻辑
     * @param properties 精确来源、Cookie 策略及外部可信恢复配置
     * @param clock 可选时钟提供者；未提供时使用 UTC 系统时钟
     */
    public BrowserSessions(StpLogic logic, BrowserSecurityProperties properties, ObjectProvider<Clock> clock) {
        this.logic = logic; this.properties = properties; this.clock = clock.getIfAvailable(Clock::systemUTC);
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
     * 通过官方登录会话 API 签发令牌，将平台扩展元数据附着于同一 Token-Session。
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
        var login = logic.createSaLoginParameter().setToken(frameworkToken(token)).setIsShare(false).setIsConcurrent(true)
                .setTimeout(ABSOLUTE_TIMEOUT_SECONDS).setActiveTimeout(IDLE_TIMEOUT_SECONDS).setRightNowCreateTokenSession(true);
        try {
            logic.createLoginSession(userId.toString(), login);
            attachSubject(token, new Subject(userId, generation, authenticationVersion,
                    now + ABSOLUTE_TIMEOUT_SECONDS, sessionId.toString(), SecuritySecrets.sha256(csrf)));
            return new Issued(token, csrf, sessionId);
        } catch (ApiException unavailable) {
            cleanupFailedIssue(token, unavailable);
            throw unavailable;
        }
    }

    /**
     * 按官方空闲期限和绝对 TTL 验证会话，只更新官方活动时间，不延长绝对期限。
     *
     * @param token 待验证的会话令牌，缺失或不是 43 字符 URL 安全编码时按未登录拒绝
     * @return 通过空闲、绝对期限及 Sa-Token 映射一致性检查的会话主体
     * @throws ApiException 会话缺失、格式非法、已到期或扩展元数据无效
     */
    public Subject subject(String token) {
        if (!validBrowserToken(token)) throw anonymous();
        String frameworkToken = frameworkToken(token);
        Object loginId = logic.getLoginIdByToken(frameworkToken);
        // 官方默认允许剩余活动期限恰为零；平台合同要求达到 1800 秒立即失效。
        if (loginId == null || logic.getTokenActiveTimeoutByToken(frameworkToken) <= 0) throw anonymous();
        SaSession tokenSession = logic.getTokenSessionByToken(frameworkToken, false);
        if (tokenSession == null) throw anonymous();
        Subject subject = storedSubject(tokenSession, loginId);
        if (clock.instant().getEpochSecond() >= subject.absoluteExpiry()) throw anonymous();
        logic.updateLastActiveToNow(frameworkToken);
        return subject;
    }

    /**
     * 一次更新官方 Token-Session 的平台元数据，用户归属只取自框架映射而不重复持久化。
     *
     * @param token 已由官方创建的会话令牌
     * @param subject 待绑定的恢复代际、认证版本、期限与 CSRF 摘要
     */
    private void attachSubject(String token, Subject subject) {
        logic.getTokenSessionByToken(frameworkToken(token)).refreshDataMap(Map.of(
                "generation", subject.generation(), "authenticationVersion", Long.toString(subject.authenticationVersion()),
                "absoluteExpiry", Long.toString(subject.absoluteExpiry()), "sessionId", subject.sessionId(), "csrfDigest", subject.csrfDigest()));
    }

    /**
     * 严格读取跨进程存储的固定文本属性，拒绝不完整或损坏的会话元数据。
     *
     * @param tokenSession 已存在的官方 Token-Session
     * @param loginId 官方令牌映射确定的用户身份
     * @return 与数据库登记可重新核验的平台主体
     * @throws ApiException 会话属性类型或身份格式不合法
     */
    private static Subject storedSubject(SaSession tokenSession, Object loginId) {
        try {
            String sessionId = field(tokenSession, "sessionId");
            UUID.fromString(sessionId);
            return new Subject(EntityId.parse(loginId.toString()), field(tokenSession, "generation"),
                    Long.parseLong(field(tokenSession, "authenticationVersion")), Long.parseLong(field(tokenSession, "absoluteExpiry")),
                    sessionId, field(tokenSession, "csrfDigest"));
        } catch (IllegalArgumentException invalid) { throw anonymous(); }
    }

    /**
     * 从官方会话中读取项目声明的非空文本属性，禁止缓存正文选择 Java 反序列化类型。
     *
     * @param session 官方返回的已反序列化会话
     * @param name 平台声明的固定属性名
     * @return 非空文本属性
     * @throws ApiException 属性缺失或不是非空文本
     */
    private static String field(SaSession session, String name) {
        Object attribute = session.get(name);
        if (!(attribute instanceof String text) || text.isEmpty()) throw anonymous();
        return text;
    }

    /**
     * 签发中断时使用同一官方退出流程清理；清理失败附在原异常上，不能返回已签发的身份。
     *
     * @param token 本次可能部分创建的会话令牌
     * @param failure 本次签发的原始不可用异常
     */
    private void cleanupFailedIssue(String token, ApiException failure) {
        try { revoke(token); }
        catch (ApiException cleanupFailure) { failure.addSuppressed(cleanupFailure); }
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
     * 委托官方退出流程同时清理 Token-Session、活动时间、令牌映射和终端登记。
     *
     * @param token 需要撤销的原始会话令牌；空闲冻结不阻止清理，缺失或非法格式不访问存储
     */
    public void revoke(String token) {
        if (!validBrowserToken(token)) return;
        logic.logoutByTokenValue(frameworkToken(token), logic.createSaLogoutParameter().setIsKeepFreezeOps(true).setIsKeepTokenSession(false));
    }

    /**
     * 在框架边界将浏览器秘密转为不可直接重放的指纹，官方终端和会话 JSON 也不保存原始令牌。
     *
     * @param browserToken 已通过外部格式校验的原始浏览器会话令牌
     * @return 仅用于官方会话 API 的 SHA-256 指纹，不发送给浏览器
     */
    private static String frameworkToken(String browserToken) { return SecuritySecrets.sha256(browserToken); }

    /**
     * 限定外部令牌为原有 32 字节熵的 URL 安全表示，拒绝将存储指纹作为 Cookie 重放。
     *
     * @param token 浏览器提交的原始会话 Cookie
     * @return 格式为固定 43 字符 URL 安全文本时为 true
     */
    private static boolean validBrowserToken(String token) { return token != null && BROWSER_TOKEN.matcher(token).matches(); }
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
     * 创建统一未登录错误，不透露会话缺失、过期或撤销的具体状态。
     *
     * @return 固定 UNAUTHENTICATED 未登录异常，尚未抛出
     */
    public static ApiException anonymous() { return new ApiException("UNAUTHENTICATED", "请先登录", HttpStatus.UNAUTHORIZED); }
}
