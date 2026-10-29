package io.lisops.controlplane.agents.integration;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.lisops.contracts.EntityId;
import io.lisops.controlplane.agents.dto.AgentTypes;
import io.lisops.foundation.http.ApiException;
import java.io.IOException;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/** 通过服务发现调用探针网关，验证返回的随机挑战和连接代际。 */
@Component
public class AgentProbeClient {
    private final io.lisops.foundation.remote.AgentRemoteApis.Probe gateway;
    private final ObjectMapper json;
    /**
     * 注入服务发现、内部通信配置和 JSON 编解码器。
     *
     * @param gateway 声明式网关探测接口
     * @param json 用于内部消息编解码的 JSON 映射器
     */
    public AgentProbeClient(io.lisops.foundation.remote.AgentRemoteApis.Probe gateway, ObjectMapper json) {
        this.gateway = gateway;
        this.json = json;
    }
    /**
     * 发起有超时和响应大小限制的随机挑战，发现或传输失败时返回统一不可用错误。
     *
     * @param agentId 目标探针的唯一标识
     * @return 与当前连接代际关联且通过随机挑战校验的基础信息探测响应
     * @throws ApiException 没有可用目标网关、远程请求失败，或响应的挑战与连接身份不匹配
     */
    public AgentTypes.Probe probe(EntityId agentId) {
        try {
            String nonce=UUID.randomUUID().toString();
            var reply = gateway.probe(Map.of("agentId", agentId, "nonce", nonce));
            return response(agentId, nonce, reply);
        } catch (feign.FeignException | IOException | ApiException failure) { throw unavailable(); }
    }

    /**
     * 验证挑战原样返回、探针标识及连接代际，剥离内部挑战字段后映射公开结果。
     *
     * @param agentId 目标探针的唯一标识
     * @param nonce 本次探测或登录使用的一次性随机挑战
     * @param node 网关返回的有界探测 JSON 对象
     * @return 与当前连接代际关联且通过随机挑战校验的基础信息探测响应
     * @throws IOException 网关返回的 JSON 无法解析或映射为探测响应
     * @throws ApiException 网关未成功返回，或响应的挑战、身份与连接代际不匹配
     */
    private AgentTypes.Probe response(EntityId agentId,String nonce,com.fasterxml.jackson.databind.JsonNode node) throws IOException {
        if (node==null || !node.isObject() || !nonce.equals(node.path("nonce").asText())) throw unavailable();
        ((com.fasterxml.jackson.databind.node.ObjectNode)node).remove("nonce");
        var probe=json.treeToValue(node,AgentTypes.Probe.class);
        if (!agentId.equals(probe.agentId()) || probe.connectionEpoch()<1 || probe.connectionEpoch()>9007199254740991L) throw unavailable();
        return probe;
    }
    /**
     * 将路由、连接或协议失败统一映射为暂不可用错误。
     *
     * @return 错误码为 {@code AGENT_ROUTE_UNAVAILABLE} 的业务异常对象，由调用方决定何时抛出
     */
    private static ApiException unavailable() { return new ApiException("AGENT_ROUTE_UNAVAILABLE","探针离线或连接路由暂时不可用",HttpStatus.SERVICE_UNAVAILABLE); }
}
