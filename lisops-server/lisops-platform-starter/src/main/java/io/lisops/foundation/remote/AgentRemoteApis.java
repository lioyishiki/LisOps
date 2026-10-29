package io.lisops.foundation.remote;

import com.fasterxml.jackson.databind.JsonNode;
import java.net.URI;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;

/** 声明探针内部 HTTP 合同；连接栅栏与业务授权仍由调用用例校验。 */
public final class AgentRemoteApis {
    private AgentRemoteApis() {}

    /** 控制面身份与连接接口，普通调用由官方负载均衡选择健康实例。 */
    @FeignClient(name = "lisops-${lisops.environment}-control-plane", contextId = "agentControl",
            configuration = RemoteFeignConfiguration.Control.class)
    public interface Control {
        /** 消费一次性注册凭据。 */
        @PostMapping("/internal/agent/v1/register") JsonNode register(@RequestBody Object registration);
        /** 验证长期凭据并取得权威身份。 */
        @PostMapping("/internal/agent/v1/authenticate") JsonNode authenticate(@RequestBody Object identity);
        /** 申请连接代次并传播幂等请求标识。 */
        @PostMapping("/internal/agent/v1/connections/allocate") JsonNode allocate(@RequestBody Object identity, @RequestHeader("X-Request-Id") String requestId);
        /** 更新精确连接的心跳。 */
        @PostMapping("/internal/agent/v1/connections/heartbeat") JsonNode heartbeat(@RequestBody Object heartbeat, @RequestHeader("X-Request-Id") String requestId);
        /** 按连接栅栏关闭租约。 */
        @PostMapping("/internal/agent/v1/connections/close") JsonNode close(@RequestBody Object identity, @RequestHeader("X-Request-Id") String requestId);
        /** 验证当前连接与凭据。 */
        @PostMapping("/internal/agent/v1/connections/validate") JsonNode validate(@RequestBody Object identity);
    }

    /** 指标提交使用独立的十二秒总期限和正文预算。 */
    @FeignClient(name = "lisops-${lisops.environment}-control-plane", contextId = "agentMetrics",
            configuration = RemoteFeignConfiguration.Metrics.class)
    public interface Metrics {
        /** 提交指标批次并返回逐点回执。 */
        @PostMapping("/internal/agent/v1/metrics/batches") JsonNode batches(@RequestBody Object batch, @RequestHeader("X-Request-Id") String requestId);
        /** 提交丢弃摘要，不确认样本入库。 */
        @PostMapping("/internal/agent/v1/metrics/discards") JsonNode discards(@RequestBody Object summary, @RequestHeader("X-Request-Id") String requestId);
    }

    /** 首跳探测通过官方发现和负载均衡寻找网关。 */
    @FeignClient(name = "lisops-${lisops.environment}-agent-gateway", contextId = "gatewayProbe",
            configuration = RemoteFeignConfiguration.Probe.class)
    public interface Probe {
        /** 发起带随机挑战的探测。 */
        @PostMapping("/internal/agent/v1/probe") JsonNode probe(@RequestBody Object challenge);
    }

    /** 首跳证据路由与在线采集共享十秒上限。 */
    @FeignClient(name = "lisops-${lisops.environment}-agent-gateway", contextId = "gatewayEvidence",
            configuration = RemoteFeignConfiguration.Evidence.class)
    public interface Evidence {
        /** 路由已授权的证据请求。 */
        @PostMapping("/internal/agent/v1/evidence") JsonNode collect(@RequestBody Object evidence);
    }

    /** 精确归属探测使用发现结果提供的 URI，禁止重新随机选择连接实例。 */
    @FeignClient(name = "ownerProbe", url = "https://owner.invalid", contextId = "ownerProbe",
            configuration = RemoteFeignConfiguration.Probe.class)
    public interface OwnerProbe {
        /** 请求已验证归属实例上的本地连接。 */
        @PostMapping("/internal/agent/v1/probe/local") JsonNode probe(URI owner, @RequestBody Object challenge);
    }

    /** 精确归属证据调用为首跳保留独立的十一秒转发预算。 */
    @FeignClient(name = "ownerEvidence", url = "https://owner.invalid", contextId = "ownerEvidence",
            configuration = RemoteFeignConfiguration.OwnerEvidence.class)
    public interface OwnerEvidence {
        /** 请求已验证归属实例上的本地证据。 */
        @PostMapping("/internal/agent/v1/evidence/local") JsonNode collect(URI owner, @RequestBody Object evidence);
    }
}
