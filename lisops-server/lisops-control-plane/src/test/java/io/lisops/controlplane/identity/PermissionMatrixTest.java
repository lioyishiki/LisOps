package io.lisops.controlplane.identity;

import io.lisops.controlplane.identity.repository.IdentityRepository;
import io.lisops.controlplane.identity.service.SecurityAccess;
import io.lisops.controlplane.identity.service.impl.AccessAudit;
import io.lisops.controlplane.identity.service.impl.SecurityAccessImpl;
import io.lisops.controlplane.identity.validation.IdentityActions;
import io.lisops.foundation.http.ApiException;
import io.lisops.foundation.security.BrowserSessions;
import io.lisops.foundation.security.TrustedRecovery;
import java.time.Clock;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 覆盖匿名、普通账户和管理员的动作与主机资源组合授权。 */
class PermissionMatrixTest {
    private static final UUID H1 = UUID.fromString("00000000-0000-0000-0000-000000000101");
    private static final UUID H2 = UUID.fromString("00000000-0000-0000-0000-000000000102");
    private static final UUID USER = UUID.fromString("00000000-0000-0000-0000-000000000201");
    /**
     * 组合认证状态、动作权限和资源范围，用于授权矩阵测试。
     *
     * @param name 用于标识该矩阵测试身份的名称
     * @param permissions 当前认证主体持有的动作权限集合
     * @param hosts 本次查询明确授权的主机标识集合；空集不匹配任何探针
     * @param authenticated 测试请求是否携带当前会话 Cookie
     */
    record Identity(String name, Set<String> permissions, Set<UUID> hosts, boolean authenticated) {}
    /**
     * 组合测试身份、动作、资源及预期响应，覆盖授权矩阵。
     *
     * @param identity 授权矩阵中包含认证状态、动作和资源范围的测试身份
     * @param action 需要校验或记录的固定动作权限标识
     * @param host 当前授权矩阵需要访问的目标主机标识
     * @param expectedStatus 授权矩阵中该组合预期的 HTTP 状态码
     */
    record Scenario(Identity identity, String action, UUID host, int expectedStatus) {}

    /**
     * 生成多种身份、动作及两台主机的笛卡尔组合，并计算预期授权状态。
     *
     * @return 覆盖各身份、动作和主机组合并带预期状态的授权测试场景流
     */
    static Stream<Scenario> scenarios() {
        List<Identity> identities = List.of(new Identity("anonymous", Set.of(), Set.of(), false),
                new Identity("no-role", Set.of(), Set.of(), true),
                new Identity("reader-h1", Set.of("host:read"), Set.of(H1), true),
                new Identity("writer-h1", Set.of("host:read", "host:write", "credential:issue"), Set.of(H1), true),
                new Identity("writer-h2", Set.of("host:read", "host:write", "credential:issue"), Set.of(H2), true),
                new Identity("admin-explicit-h1", IdentityActions.ALL, Set.of(H1), true));
        return identities.stream().flatMap(identity -> List.of("host:read", "host:write", "host:grant", "credential:issue")
                .stream().flatMap(action -> List.of(H1, H2).stream().map(host -> new Scenario(identity, action, host,
                        !identity.authenticated() ? 401 : identity.permissions().contains(action) && identity.hosts().contains(host) ? 200 : 403))));
    }

    /**
     * 逐组合验证授权结果，拒绝路径不得触发受保护副作用。
     *
     * @param scenario 包含测试身份、动作、主机和预期状态的授权矩阵组合
     */
    @ParameterizedTest @MethodSource("scenarios")
    void everyIdentityActionAndResourceCombinationGuardsTheSideEffect(Scenario scenario) {
        var access = accessFor(scenario.identity());
        var writes = new AtomicInteger();
        if (scenario.expectedStatus() == 200) {
            assertDoesNotThrow(() -> guardedMutation(access, scenario, writes));
            assertEquals(1, writes.get());
        } else {
            ApiException rejection = assertThrows(ApiException.class, () -> guardedMutation(access, scenario, writes));
            assertEquals(scenario.expectedStatus(), rejection.status().value());
            assertEquals(0, writes.get());
        }
    }
    /** 解除测试线程的请求绑定，隔离矩阵用例身份。 */
    @AfterEach void detach() { RequestContextHolder.resetRequestAttributes(); }
    /**
     * 只有动作和资源两类校验均通过后才累计测试写入。
     *
     * @param access 逐请求读取权威状态的动作与主机资源授权组件
     * @param scenario 包含测试身份、动作、主机和预期状态的授权矩阵组合
     * @param writes 只有授权全部通过才递增的测试副作用计数
     */
    private static void guardedMutation(SecurityAccess access, Scenario scenario, AtomicInteger writes) {
        access.requireAction(scenario.action());
        access.requireHost(scenario.host());
        writes.incrementAndGet();
    }
    /**
     * 为指定矩阵身份构造当前会话、动作与显式资源范围依赖。
     *
     * @param identity 授权矩阵中包含认证状态、动作和资源范围的测试身份
     * @return 可按测试身份控制动作与资源范围的授权组件
     */
    private static SecurityAccess accessFor(Identity identity) {
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(new MockHttpServletRequest()));
        var sessions = mock(BrowserSessions.class);
        var identities = mock(IdentityRepository.class);
        var recovery = mock(TrustedRecovery.class);
        when(recovery.current()).thenReturn(new TrustedRecovery.Current("current", 1));
        when(sessions.token(any())).thenReturn("token");
        if (!identity.authenticated()) when(sessions.subject("token")).thenThrow(BrowserSessions.anonymous());
        else when(sessions.subject("token")).thenReturn(new BrowserSessions.Subject(USER, "current", 0, Long.MAX_VALUE, UUID.randomUUID().toString(), "csrf"));
        when(identities.account(USER)).thenReturn(new IdentityRepository.Account(USER, identity.name(), "unused", true, 0, 0, "current", 0, null));
        when(identities.sessionActive(any(), any())).thenReturn(true);
        when(identities.permissions(USER)).thenReturn(identity.permissions());
        when(identities.visibleHosts(USER, "current")).thenReturn(identity.hosts());
        return new SecurityAccessImpl(sessions, identities, recovery, mock(AccessAudit.class), Clock.systemUTC());
    }
}
