package io.lisops.controlplane.evidence.integration;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import feign.FeignException;
import io.lisops.controlplane.evidence.dto.EvidenceTypes;
import io.lisops.controlplane.evidence.validation.EvidenceResponsePolicy;
import io.lisops.foundation.remote.AgentRemoteApis;
import org.springframework.stereotype.Component;

/** 通过官方 Feign 与负载均衡路由已授权证据，保留十秒总期限。 */
@Component
public class EvidenceGatewayClient {
    private final AgentRemoteApis.Evidence gateway;
    private final ObjectMapper json;

    /** 注入声明式证据接口与项目 JSON 映射器。 */
    public EvidenceGatewayClient(AgentRemoteApis.Evidence gateway, ObjectMapper json) {
        this.gateway = gateway;
        this.json = json;
    }

    /** 请求有界在线采集；发现、传输及解码故障不能返回空健康结果。 */
    public EvidenceTypes.Response collect(EvidenceTypes.Request evidence) {
        try {
            return json.treeToValue(gateway.collect(evidence), EvidenceTypes.Response.class);
        } catch (FeignException | JsonProcessingException unavailable) {
            throw EvidenceResponsePolicy.unavailable("EVIDENCE_ROUTE_UNAVAILABLE");
        } catch (io.lisops.foundation.http.ApiException rejected) {
            throw EvidenceResponsePolicy.unavailable("EVIDENCE_ROUTE_UNAVAILABLE");
        }
    }
}
