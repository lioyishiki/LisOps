package io.lisops.foundation.security;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import cn.dev33.satoken.SaManager;
import cn.dev33.satoken.config.SaTokenConfig;
import cn.dev33.satoken.dao.SaTokenDao;
import cn.dev33.satoken.stp.StpLogic;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.lisops.contracts.EntityId;
import io.lisops.foundation.http.ApiException;
import jakarta.servlet.http.Cookie;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;

/** 执行真实 Sa-Token 和项目 JSON DAO，仅以受控内存存储替代 Redis 网络边界。 */
class BrowserSessionsTest {
    private final EntityId userId = new EntityId(9007199254740993L);
    private final String generation = SecuritySecrets.randomToken();
    private final Map<String, StoredText> stored = new HashMap<>();
    private final AtomicReference<Instant> now = new AtomicReference<>(Instant.now());
    private final SecurityRedis redis = mock(SecurityRedis.class);
    private SaTokenDao previousDao;
    private Map<String, StpLogic> previousLogics;
    private SaTokenDao dao;
    private StpLogic logic;
    private BrowserSessions sessions;

    /** 绑定真实框架及可替换业务时钟，并保存全局持久层以隔离测试。 */
    @BeforeEach void configureFrameworkSession() {
        previousDao = SaManager.getSaTokenDao();
        previousLogics = new HashMap<>(SaManager.stpLogicMap);
        configureRedisBoundary();
        dao = new SaTokenRedisDao(redis, new ObjectMapper());
        SaManager.setSaTokenDao(dao);
        logic = new StpLogic("lisops").setConfig(new SaTokenConfig().setTimeout(28800).setActiveTimeout(1800)
                .setIsShare(false).setAutoRenew(false).setIsLog(false).setIsPrint(false));
        Clock clock = mock(Clock.class);
        when(clock.instant()).thenAnswer(invocation -> now.get());
        var clocks = new StaticListableBeanFactory();
        clocks.addBean("clock", clock);
        sessions = new BrowserSessions(logic, new BrowserSecurityProperties(List.of("http://localhost:5173"),
                true, "x".repeat(32), Path.of("."), "key", "key-id"), clocks.getBeanProvider(Clock.class));
    }

    /** 恢复全局 DAO 与登录逻辑，避免官方 SaSession 的全局调用污染其它测试。 */
    @AfterEach void restoreFrameworkGlobals() {
        SaManager.setSaTokenDao(previousDao);
        SaManager.stpLogicMap.clear();
        SaManager.stpLogicMap.putAll(previousLogics);
    }

    /** 验证官方会话完整 JSON 往返、扩展元数据和退出，键和值都不保存浏览器原始秘密。 */
    @Test void officialSessionsOwnMetadataAndLogoutWithoutParallelRedisState() {
        var issued = sessions.issue(userId, generation, 7);
        assertTrue(issued.token().matches("[A-Za-z0-9_-]{43}"));
        var subject = sessions.subject(issued.token());
        assertEquals(userId, subject.userId());
        assertEquals(generation, subject.generation());
        assertEquals(7, subject.authenticationVersion());
        assertEquals(issued.sessionId().toString(), subject.sessionId());
        assertEquals(issued.csrfToken(), sessions.csrfToken(issued.token()));
        assertNotNull(logic.getTokenSessionByToken(frameworkToken(issued.token()), false));
        assertEquals(userId.toString(), logic.getLoginIdByToken(frameworkToken(issued.token())));
        assertNull(logic.getLoginIdByToken(issued.token()));
        assertTrue(stored.keySet().stream().allMatch(key -> key.matches("sa:[a-f0-9]{64}")));
        assertTrue(stored.values().stream().noneMatch(entry -> entry.content().contains(issued.token())
                || entry.content().contains(issued.csrfToken())));
        assertEquals(401, assertThrows(ApiException.class, () -> sessions.subject(frameworkToken(issued.token()))).status().value());
        sessions.revoke(frameworkToken(issued.token()));
        sessions.revoke(null);
        assertEquals(userId, sessions.subject(issued.token()).userId());
        sessions.revoke(issued.token());
        assertEquals(401, assertThrows(ApiException.class, () -> sessions.subject(issued.token())).status().value());
        assertNull(logic.getTokenSessionByToken(frameworkToken(issued.token()), false));
        assertTrue(stored.isEmpty());
    }

    /** 验证官方活动时间可续而绝对 TTL 不延长，空闲达到三十分钟时立即拒绝且仍可退出清理。 */
    @Test void frameworkActivityNeverExtendsTheAbsoluteTtlAndIdleBoundaryRejects() {
        var issued = sessions.issue(userId, generation, 0);
        String token = frameworkToken(issued.token());
        String mapping = "sa:" + SecuritySecrets.sha256(logic.splicingKeyTokenValue(token));
        long absoluteDeadline = stored.get(mapping).expiresAt();
        dao.update(logic.splicingKeyLastActiveTime(token), Long.toString(System.currentTimeMillis() - 1_799_000));
        assertEquals(userId, sessions.subject(issued.token()).userId());
        assertEquals(absoluteDeadline, stored.get(mapping).expiresAt());
        assertTrue(logic.getTokenActiveTimeoutByToken(token) > 1790);
        dao.update(logic.splicingKeyLastActiveTime(token), Long.toString(System.currentTimeMillis() - 1_800_000));
        assertEquals(401, assertThrows(ApiException.class, () -> sessions.subject(issued.token())).status().value());
        sessions.revoke(issued.token());
        assertTrue(stored.isEmpty());
    }

    /** 验证八小时业务边界以及官方 Token-Session 缺失都不能被自动重建成有效身份。 */
    @Test void absoluteExpiryAndMissingFrameworkSessionFailClosed() {
        var issued = sessions.issue(userId, generation, 0);
        now.updateAndGet(instant -> instant.plusSeconds(28800));
        assertEquals(401, assertThrows(ApiException.class, () -> sessions.subject(issued.token())).status().value());
        var missing = sessions.issue(userId, generation, 0);
        logic.deleteTokenSession(frameworkToken(missing.token()));
        assertEquals(401, assertThrows(ApiException.class, () -> sessions.subject(missing.token())).status().value());
        assertNull(logic.getTokenSessionByToken(frameworkToken(missing.token()), false));
    }

    /** 验证 CSRF 仍绑定当前 Cookie 会话，另一会话的合法 CSRF 不能通用。 */
    @Test void csrfRemainsBoundToTheCurrentFrameworkSession() {
        var first = sessions.issue(userId, generation, 0);
        var second = sessions.issue(userId, generation, 0);
        var request = new MockHttpServletRequest();
        request.setCookies(new Cookie("lisops_local_session", first.token()));
        request.addHeader("X-CSRF-Token", second.csrfToken());
        assertEquals(403, assertThrows(ApiException.class, () -> sessions.requireCsrf(request)).status().value());
        request.removeHeader("X-CSRF-Token");
        request.addHeader("X-CSRF-Token", first.csrfToken());
        assertDoesNotThrow(() -> sessions.requireCsrf(request));
    }

    /** 验证元数据写入失败时签发不会返回身份，并由同一官方退出机制清理部分创建状态。 */
    @Test void metadataFailureCannotReturnAnIssuedIdentity() {
        doAnswer(invocation -> {
            String encoded = invocation.getArgument(2);
            if (encoded.contains("\"generation\"")) throw unavailable();
            return replaceExisting(((List<?>) invocation.getArgument(1)).getFirst().toString(), encoded);
        }).when(redis).eval(any(), anyList(), anyString());
        assertEquals(503, assertThrows(ApiException.class, () -> sessions.issue(userId, generation, 0)).status().value());
        assertTrue(stored.isEmpty());
    }

    /** 验证有效会话遇到 Redis 故障时直接拒绝，不能退回框架或进程本地状态。 */
    @Test void redisFailureCannotFallBackToLocalSessionObjects() {
        var issued = sessions.issue(userId, generation, 0);
        when(redis.get(anyString())).thenThrow(unavailable());
        assertEquals("AUTH_UNAVAILABLE", assertThrows(ApiException.class, () -> sessions.subject(issued.token())).code());
    }

    /** 为真实项目 DAO 提供字符串、TTL 及仅更新已有键的 Redis 边界行为。 */
    private void configureRedisBoundary() {
        when(redis.get(anyString())).thenAnswer(invocation -> {
            StoredText entry = existing(invocation.getArgument(0));
            return entry == null ? null : entry.content();
        });
        doAnswer(invocation -> {
            stored.put(invocation.getArgument(0), new StoredText(invocation.getArgument(1),
                    System.currentTimeMillis() + (long) invocation.getArgument(2) * 1000));
            return null;
        }).when(redis).put(anyString(), anyString(), anyLong());
        doAnswer(invocation -> stored.remove(invocation.getArgument(0))).when(redis).delete(anyString());
        configureRedisExpiry();
        when(redis.eval(any(), anyList(), anyString())).thenAnswer(invocation ->
                replaceExisting(((List<?>) invocation.getArgument(1)).getFirst().toString(), invocation.getArgument(2)));
    }

    /** 模拟服务端期限；官方会话更新内容时必须保留已设置的绝对期限。 */
    private void configureRedisExpiry() {
        when(redis.ttl(anyString())).thenAnswer(invocation -> {
            StoredText entry = existing(invocation.getArgument(0));
            return entry == null ? -2L : (entry.expiresAt() - System.currentTimeMillis()) / 1000;
        });
        doAnswer(invocation -> {
            String key = invocation.getArgument(0);
            StoredText entry = existing(key);
            if (entry != null) stored.put(key, new StoredText(entry.content(),
                    System.currentTimeMillis() + (long) invocation.getArgument(1) * 1000));
            return null;
        }).when(redis).expire(anyString(), anyLong());
    }

    /**
     * 仅更新仍存在的存储值，模拟项目 DAO 的 KEEPTTL 原子更新合同。
     *
     * @param key 已摘要化的逻辑键
     * @param content 待更新的 JSON 或框架字符串
     * @return 成功更新为一，已不存在为零
     */
    private long replaceExisting(String key, String content) {
        StoredText entry = existing(key);
        if (entry == null) return 0;
        stored.put(key, new StoredText(content, entry.expiresAt()));
        return 1;
    }

    /**
     * 查询仍在期限内的模拟 Redis 记录，到期记录按缺失处理。
     *
     * @param key 已摘要化的逻辑键
     * @return 尚未到期的文本记录，缺失或到期为 null
     */
    private StoredText existing(String key) {
        StoredText entry = stored.get(key);
        if (entry != null && entry.expiresAt() <= System.currentTimeMillis()) {
            stored.remove(key);
            return null;
        }
        return entry;
    }

    /** @return 不含连接或会话材料的固定 Redis 不可用异常 */
    private static ApiException unavailable() {
        return new ApiException("AUTH_UNAVAILABLE", "身份服务暂时不可用", HttpStatus.SERVICE_UNAVAILABLE);
    }

    /**
     * 通过与生产相同的单向边界访问官方会话状态，不把浏览器原始令牌交给框架持久化。
     *
     * @param browserToken 测试签发的原始浏览器会话令牌
     * @return 官方 API 使用的不可直接重放指纹
     */
    private static String frameworkToken(String browserToken) { return SecuritySecrets.sha256(browserToken); }

    /**
     * 模拟 Redis 存储记录，仅用于驱动真实框架和 JSON DAO 的边界回归。
     *
     * @param content 序列化文本
     * @param expiresAt 服务端绝对到期毫秒
     */
    private record StoredText(String content, long expiresAt) {}
}
