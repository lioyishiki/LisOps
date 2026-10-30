package io.lisops.foundation.remote;

import com.fasterxml.jackson.databind.JsonNode;
import java.net.URI;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;

/** 声明探针内部 HTTP 合同；连接栅栏与业务授权仍由调用用例校验。 */
public final class AgentRemoteApis {
    /**
     * 仅作为内部 Feign 合同的命名容器，禁止创建无业务职责的实例。
     */
    private AgentRemoteApis() {}

    /** 控制面身份与连接接口，普通调用由官方负载均衡选择健康实例。 */
    @FeignClient(name = "lisops-${lisops.environment}-control-plane", contextId = "agentControl",
            configuration = RemoteFeignConfiguration.Control.class)
    public interface Control {
        /**
         * 消费一次性注册凭据。
         *
         * @param registration 包含一次性引导凭据、目标主机及探针声明的注册请求
         * @return 新探针身份及本次签发的明文凭据，调用方必须安全保存且不得记录日志
         */
        @PostMapping("/internal/agent/v1/register") JsonNode register(@RequestBody Object registration);
        /**
         * 验证长期凭据并取得权威身份。
         *
         * @param identity 待验证的探针标识及长期凭据
         * @return 通过当前代际和凭据校验的权威身份与凭据版本
         */
        @PostMapping("/internal/agent/v1/authenticate") JsonNode authenticate(@RequestBody Object identity);
        /**
         * 申请连接代次并传播幂等请求标识。
         *
         * @param identity 携带探针凭据和网关连接信息的分配请求
         * @param requestId 传播至控制面的本次调用标识
         * @return 本次分配持久化的连接代次与恢复代际
         */
        @PostMapping("/internal/agent/v1/connections/allocate") JsonNode allocate(@RequestBody Object identity, @RequestHeader("X-Request-Id") String requestId);
        /**
         * 更新精确连接的心跳。
         *
         * @param heartbeat 包含连接栅栏、平台信息和采集摘要的心跳请求
         * @param requestId 传播至控制面的本次心跳调用标识
         * @return 心跳是否被接受、有效接收时刻及在线状态
         */
        @PostMapping("/internal/agent/v1/connections/heartbeat") JsonNode heartbeat(@RequestBody Object heartbeat, @RequestHeader("X-Request-Id") String requestId);
        /**
         * 按连接栅栏关闭租约。
         *
         * @param identity 携带目标连接栅栏和断开原因的关闭请求
         * @param requestId 传播至控制面的本次关闭调用标识
         * @return 关闭请求是否仍匹配并作用于当前连接的结果
         */
        @PostMapping("/internal/agent/v1/connections/close") JsonNode close(@RequestBody Object identity, @RequestHeader("X-Request-Id") String requestId);
        /**
         * 验证当前连接与凭据。
         *
         * @param identity 包含当前凭据及完整连接栅栏的复核请求
         * @return 当前凭据与连接栅栏是否有效的复核结论
         */
        @PostMapping("/internal/agent/v1/connections/validate") JsonNode validate(@RequestBody Object identity);
    }

    /** 指标提交使用独立的十二秒总期限和正文预算。 */
    @FeignClient(name = "lisops-${lisops.environment}-control-plane", contextId = "agentMetrics",
            configuration = RemoteFeignConfiguration.Metrics.class)
    public interface Metrics {
        /**
         * 提交指标批次并返回逐点回执。
         *
         * @param batch 包含可信连接身份及指标样本的批次请求
         * @param requestId 传播至控制面的本次指标调用标识
         * @return 各指标点的持久化、重试或拒绝结果
         */
        @PostMapping("/internal/agent/v1/metrics/batches") JsonNode batches(@RequestBody Object batch, @RequestHeader("X-Request-Id") String requestId);
        /**
         * 提交丢弃摘要，不确认样本入库。
         *
         * @param summary 包含可信连接上下文及无值丢弃记录的摘要请求
         * @param requestId 传播至控制面的本次摘要调用标识
         * @return 仅确认摘要持久接收的回执，不表示指标样本已入库
         */
        @PostMapping("/internal/agent/v1/metrics/discards") JsonNode discards(@RequestBody Object summary, @RequestHeader("X-Request-Id") String requestId);
    }

    /** 首跳探测通过官方发现和负载均衡寻找网关。 */
    @FeignClient(name = "lisops-${lisops.environment}-agent-gateway", contextId = "gatewayProbe",
            configuration = RemoteFeignConfiguration.Probe.class)
    public interface Probe {
        /**
         * 发起带随机挑战的探测。
         *
         * @param challenge 指定目标探针与本次随机挑战的请求
         * @return 精确归属连接返回并校验后的探测响应
         */
        @PostMapping("/internal/agent/v1/probe") JsonNode probe(@RequestBody Object challenge);
    }

    /** 首跳证据路由与在线采集共享十秒上限。 */
    @FeignClient(name = "lisops-${lisops.environment}-agent-gateway", contextId = "gatewayEvidence",
            configuration = RemoteFeignConfiguration.Evidence.class)
    public interface Evidence {
        /**
         * 路由已授权的证据请求。
         *
         * @param evidence 携带授权、连接代次、期限及关联标识的证据采集请求
         * @return 当前目标连接返回并校验后的证据响应
         */
        @PostMapping("/internal/agent/v1/evidence") JsonNode collect(@RequestBody Object evidence);
    }

    /** 精确归属探测使用发现结果提供的 URI，禁止重新随机选择连接实例。 */
    @FeignClient(name = "ownerProbe", url = "https://owner.invalid", contextId = "ownerProbe",
            configuration = RemoteFeignConfiguration.Probe.class)
    public interface OwnerProbe {
        /**
         * 请求已验证归属实例上的本地连接。
         *
         * @param owner 从可信发现结果确定的精确归属网关地址
         * @param challenge 包含随机挑战及完整连接栅栏的转发请求
         * @return 指定归属网关当前本地连接的探测响应
         */
        @PostMapping("/internal/agent/v1/probe/local") JsonNode probe(URI owner, @RequestBody Object challenge);
    }

    /** 精确归属证据调用为首跳保留独立的十一秒转发预算。 */
    @FeignClient(name = "ownerEvidence", url = "https://owner.invalid", contextId = "ownerEvidence",
            configuration = RemoteFeignConfiguration.OwnerEvidence.class)
    public interface OwnerEvidence {
        /**
         * 请求已验证归属实例上的本地证据。
         *
         * @param owner 从可信发现结果确定的精确归属网关地址
         * @param evidence 携带原始授权请求及完整连接栅栏的证据转发对象
         * @return 指定归属网关当前本地连接的证据响应
         */
        @PostMapping("/internal/agent/v1/evidence/local") JsonNode collect(URI owner, @RequestBody Object evidence);
    }
}
