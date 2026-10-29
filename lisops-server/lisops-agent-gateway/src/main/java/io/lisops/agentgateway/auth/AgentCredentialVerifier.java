package io.lisops.agentgateway.auth;

import io.lisops.agentgateway.connection.AgentRoute;
import io.lisops.contracts.EntityId;
import io.lisops.foundation.config.RuntimeProperties;
import io.lisops.foundation.http.ApiException;
import java.time.Instant;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/** 在升级 WebSocket 前验证探针凭据，并由控制面分配全局递增连接代次。 */
@Component
public final class AgentCredentialVerifier {
    private final AgentControlClient control;
    private final RuntimeProperties runtime;
    /**
     * 绑定控制面客户端和本实例标识，用于生成连接归属。
     *
     * @param control 调用控制面探针内部身份及连接接口的客户端
     * @param runtime 当前服务角色、实例和运行边界配置
     */
    public AgentCredentialVerifier(AgentControlClient control, RuntimeProperties runtime) {
        this.control = control; this.runtime = runtime;
    }

    /**
     * 严格检查认证头格式、控制面身份及分配结果，生成已认证连接上下文。
     *
     * @param agentId 当前探针的协议标识
     * @param authorization 唯一 Authorization 头，内容应为 Bearer 探针凭据
     * @return 经过身份验证且已获得全局代次的连接上下文，不为 null
     * @throws ApiException 凭据头格式、控制面身份或分配代次不符合当前身份契约
     */
    public AuthenticatedConnection authenticate(String agentId, String authorization) {
        try { EntityId.parse(agentId); }
        catch (IllegalArgumentException invalid) { throw rejected(); }
        if (authorization == null
                || !authorization.matches("Bearer lisagent2\\.[A-Za-z0-9_-]{43}\\.[1-9][0-9]{0,18}\\.[A-Za-z0-9_-]{43}")) throw rejected();
        String credential = authorization.substring(7);
        var identity = control.authenticate(agentId, credential);
        String generation = identity.path("recoveryGeneration").asText("");
        if (!agentId.equals(identity.path("agentId").asText()) || !generation.matches("[A-Za-z0-9_-]{43}")) throw rejected();
        var proposed = new AgentRoute(agentId, runtime.instanceId(), UUID.randomUUID().toString(), "1",
                Instant.now().plusSeconds(30).toString(), generation);
        var allocation = control.allocate(proposed, credential, UUID.randomUUID().toString());
        var epochNode = allocation.path("connectionEpoch");
        if (!epochNode.isIntegralNumber() || !epochNode.canConvertToLong()) throw rejected();
        long epoch = epochNode.longValue();
        if (epoch < 1 || epoch > 9007199254740991L || !agentId.equals(allocation.path("agentId").asText())
                || !generation.equals(allocation.path("recoveryGeneration").asText())) throw rejected();
        var route = new AgentRoute(agentId, proposed.gatewayId(), proposed.connectionId(), Long.toString(epoch), proposed.leaseExpiresAt(), generation);
        return new AuthenticatedConnection(route, credential);
    }

    /**
     * 握手成功后的连接身份及内存凭据；字符串表示必须隐藏凭据。
     *
     * @param route 需要验证或维护的完整连接租约
     * @param credential 仅供服务端身份复核的探针长期凭据，禁止记录或公开
     */
    public record AuthenticatedConnection(AgentRoute route, String credential) {
        /**
         * 仅输出探针标识，固定遮蔽长期凭据以防诊断日志泄露。
         *
         * @return 只包含探针标识并遮蔽凭据的诊断文本
         */
        @Override public String toString() { return "AuthenticatedConnection[agentId=" + route.agentId() + ",credential=REDACTED]"; }
    }
    /**
     * 创建统一身份拒绝响应，避免泄露凭据验证的内部原因。
     *
     * @return 固定 AGENT_AUTH_REJECTED 未认证异常，尚未抛出
     */
    private static ApiException rejected() { return new ApiException("AGENT_AUTH_REJECTED", "探针身份验证失败", HttpStatus.UNAUTHORIZED); }
}
