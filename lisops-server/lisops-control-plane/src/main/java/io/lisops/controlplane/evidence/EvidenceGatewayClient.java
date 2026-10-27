package io.lisops.controlplane.evidence;

import com.alibaba.nacos.api.exception.NacosException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.lisops.foundation.agent.AgentServiceProperties;
import io.lisops.foundation.http.BoundedHttpTransport;
import io.lisops.foundation.http.RequestContext;
import io.lisops.foundation.registry.ServiceRegistry;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.time.Duration;
import java.util.UUID;
import okhttp3.MediaType;
import okhttp3.RequestBody;
import org.springframework.stereotype.Component;

/** 使用内部服务身份和十秒总期限请求Gateway路由真实WSS证据。 */
@Component
public class EvidenceGatewayClient {
    private final ServiceRegistry registry;
    private final AgentServiceProperties properties;
    private final ObjectMapper json;
    private final BoundedHttpTransport transport=new BoundedHttpTransport(Duration.ofSeconds(10),Duration.ofSeconds(2),262144);
    /**
     * 注入发现、内部身份与编码。
     * @param registry Gateway服务发现
     * @param properties 内部服务身份
     * @param json JSON编码
     */
    public EvidenceGatewayClient(ServiceRegistry registry,AgentServiceProperties properties,ObjectMapper json) {
        this.registry=registry; this.properties=properties; this.json=json;
    }
    /**
     * 请求一个有界采集；故障不会转换为空健康结果。
     * @param evidence 已授权请求
     * @return Gateway核验并关联的响应
     * @throws io.lisops.foundation.http.ApiException Gateway 未发现、路由拒绝，或发现、传输、响应解码失败
     */
    public EvidenceTypes.Response collect(EvidenceTypes.Request evidence) {
        try {
            var gateways=registry.instances("agent-gateway");
            if (gateways.isEmpty()) throw EvidenceRequestAuthorizer.unavailable("AGENT_ROUTE_UNAVAILABLE");
            var gateway=gateways.getFirst(); byte[] encoded=json.writeValueAsBytes(evidence);
            RequestContext context=RequestContext.current();
            var request=new okhttp3.Request.Builder().url(properties.internalEndpoint(gateway.getIp(),gateway.getPort(),"/internal/agent/v1/evidence").toString())
                    .header("X-Lisops-Agent-Service-Token",properties.serviceToken())
                    .header("X-Request-Id",context==null?UUID.randomUUID().toString():context.requestId()).post(RequestBody.create(encoded,MediaType.get("application/json")));
            if (context!=null) request.header("traceparent",context.traceparent());
            var response=transport.exchange(request.build());
            if (response.statusCode()!=200) throw EvidenceRequestAuthorizer.unavailable("EVIDENCE_ROUTE_UNAVAILABLE");
            return json.readValue(response.body(),EvidenceTypes.Response.class);
        } catch (NacosException | IOException unavailable) { throw EvidenceRequestAuthorizer.unavailable("EVIDENCE_ROUTE_UNAVAILABLE"); }
    }
    /** 关闭连接池并取消未完成的证据路由请求。 */
    @PreDestroy public void close() { transport.close(); }
}
