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

@Component
public class AgentProbeClient {
    private final ServiceRegistry registry;
    private final AgentServiceProperties properties;
    private final ObjectMapper json;
    private final BoundedHttpTransport transport=new BoundedHttpTransport(Duration.ofSeconds(8),Duration.ofSeconds(2),65536);
    public AgentProbeClient(ServiceRegistry registry,AgentServiceProperties properties,ObjectMapper json) {
        this.registry=registry; this.properties=properties; this.json=json;
    }
    public AgentTypes.Probe probe(UUID agentId) {
        try {
            String nonce=UUID.randomUUID().toString();
            var response=transport.exchange(request(agentId,nonce));
            if (response.statusCode()!=200) throw unavailable();
            return response(agentId,nonce,response.body());
        } catch (NacosException | IOException failure) { throw unavailable(); }
    }

    private Request request(UUID agentId,String nonce) throws IOException,NacosException {
        var gateways=registry.instances("agent-gateway");
        if (gateways.isEmpty()) throw unavailable();
        var entry=gateways.getFirst();
        byte[] body=json.writeValueAsBytes(Map.of("agentId",agentId,"nonce",nonce));
        return new Request.Builder().url(properties.internalEndpoint(entry.getIp(),entry.getPort(),"/internal/agent/v1/probe").toString())
                .header("X-Lisops-Agent-Service-Token",properties.serviceToken()).post(RequestBody.create(body,MediaType.get("application/json"))).build();
    }

    private AgentTypes.Probe response(UUID agentId,String nonce,byte[] reply) throws IOException {
        var node=json.readTree(reply);
        if (node==null || !node.isObject() || !nonce.equals(node.path("nonce").asText())) throw unavailable();
        ((com.fasterxml.jackson.databind.node.ObjectNode)node).remove("nonce");
        var probe=json.treeToValue(node,AgentTypes.Probe.class);
        if (!agentId.equals(probe.agentId()) || probe.connectionEpoch()<1 || probe.connectionEpoch()>9007199254740991L) throw unavailable();
        return probe;
    }
    private static ApiException unavailable() { return new ApiException("AGENT_ROUTE_UNAVAILABLE","探针离线或连接路由暂时不可用",HttpStatus.SERVICE_UNAVAILABLE); }
    @PreDestroy public void close() { transport.close(); }
}
