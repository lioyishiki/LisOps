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

    /**
     * 注入声明式证据接口与项目 JSON 映射器。
     *
     * @param gateway 负责发现与有界传输的声明式网关证据接口
     * @param json 用于映射类型化证据响应的项目 JSON 配置
     */
    public EvidenceGatewayClient(AgentRemoteApis.Evidence gateway, ObjectMapper json) {
        this.gateway = gateway;
        this.json = json;
    }

    /**
     * 请求有界在线采集；发现、传输及解码故障不能返回空健康结果。
     *
     * @param evidence 已包含目标身份与采集窗口的内部证据请求
     * @return 网关返回的类型化采集响应，保留不可用与质量语义
     */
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
