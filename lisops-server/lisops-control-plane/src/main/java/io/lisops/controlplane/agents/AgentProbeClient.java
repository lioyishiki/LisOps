package io.lisops.controlplane.agents;

import com.alibaba.nacos.api.exception.NacosException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.lisops.foundation.agent.AgentServiceProperties;
import io.lisops.foundation.http.ApiException;
import io.lisops.foundation.http.BoundedHttpTransport;
import io.lisops.foundation.registry.ServiceRegistry;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import okhttp3.MediaType;
import okhttp3.Request;
import okhttp3.RequestBody;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/** 通过服务发现调用探针网关，验证返回的随机挑战和连接代际。 */
@Component
public class AgentProbeClient {
    private final ServiceRegistry registry;
    private final AgentServiceProperties properties;
    private final ObjectMapper json;
    private final BoundedHttpTransport transport=new BoundedHttpTransport(Duration.ofSeconds(8),Duration.ofSeconds(2),65536);
    /**
     * 注入服务发现、内部通信配置和 JSON 编解码器。
     *
     * @param registry 用于查找网关可用实例的服务注册发现组件
     * @param properties 探针内部服务身份与传输安全配置
     * @param json 用于内部消息编解码的 JSON 映射器
     */
    public AgentProbeClient(ServiceRegistry registry,AgentServiceProperties properties,ObjectMapper json) {
        this.registry=registry; this.properties=properties; this.json=json;
    }
    /**
     * 发起有超时和响应大小限制的随机挑战，发现或传输失败时返回统一不可用错误。
     *
     * @param agentId 目标探针的唯一标识
     * @return 与当前连接代际关联且通过随机挑战校验的基础信息探测响应
     * @throws ApiException 没有可用目标网关、远程请求失败，或响应的挑战与连接身份不匹配
     */
    public AgentTypes.Probe probe(UUID agentId) {
        try {
            String nonce=UUID.randomUUID().toString();
            var response=transport.exchange(request(agentId,nonce));
            if (response.statusCode()!=200) throw unavailable();
            return response(agentId,nonce,response.body());
        } catch (NacosException | IOException failure) { throw unavailable(); }
    }

    /**
     * 从注册中心选择探针网关，并附内部服务身份发送探针标识和随机挑战。
     *
     * @param agentId 目标探针的唯一标识
     * @param nonce 本次探测或登录使用的一次性随机挑战
     * @return 已附服务身份、探针标识和随机挑战的网关内部 POST 请求
     * @throws IOException 将探针标识和随机挑战编码为 JSON 失败
     * @throws NacosException 注册中心网关实例查询失败
     * @throws ApiException 注册中心没有与当前路由对应的可用网关
     */
    private Request request(UUID agentId,String nonce) throws IOException,NacosException {
        var gateways=registry.instances("agent-gateway");
        if (gateways.isEmpty()) throw unavailable();
        var entry=gateways.getFirst();
        byte[] body=json.writeValueAsBytes(Map.of("agentId",agentId,"nonce",nonce));
        return new Request.Builder().url(properties.internalEndpoint(entry.getIp(),entry.getPort(),"/internal/agent/v1/probe").toString())
                .header("X-Lisops-Agent-Service-Token",properties.serviceToken()).post(RequestBody.create(body,MediaType.get("application/json"))).build();
    }

    /**
     * 验证挑战原样返回、探针标识及连接代际，剥离内部挑战字段后映射公开结果。
     *
     * @param agentId 目标探针的唯一标识
     * @param nonce 本次探测或登录使用的一次性随机挑战
     * @param reply 网关返回的有界探测 JSON 原始字节
     * @return 与当前连接代际关联且通过随机挑战校验的基础信息探测响应
     * @throws IOException 网关返回的 JSON 无法解析或映射为探测响应
     * @throws ApiException 网关未成功返回，或响应的挑战、身份与连接代际不匹配
     */
    private AgentTypes.Probe response(UUID agentId,String nonce,byte[] reply) throws IOException {
        var node=json.readTree(reply);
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
    /** 组件销毁时关闭 HTTP 连接池与传输资源。 */
    @PreDestroy public void close() { transport.close(); }
}
