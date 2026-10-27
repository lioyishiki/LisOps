package io.lisops.agentgateway.connection;

import io.micrometer.core.instrument.MeterRegistry;
import java.util.function.ToDoubleFunction;
import org.springframework.stereotype.Component;

/** 集中记录探针拒绝、心跳和连接数量，调用方仅传入固定原因码。 */
@Component
public final class GatewayMetrics {
    private final MeterRegistry registry;
    /**
     * 绑定应用指标注册表，统一网关连接指标出口。
     *
     * @param registry 记录应用计数、耗时和连接数量的指标注册表
     */
    public GatewayMetrics(MeterRegistry registry) { this.registry = registry; }
    /**
     * 按固定拒绝原因累计失败次数，避免凭据或原始报文成为标签。
     *
     * @param reason 固定且可安全用于指标或关闭帧的原因码
     */
    public void rejected(String reason) { registry.counter("lisops.agent.rejections", "reason", reason).increment(); }
    /** 累计控制面已接受的有效心跳次数。 */
    public void heartbeat() { registry.counter("lisops.agent.heartbeats").increment(); }
    /** 累计完成身份和路由登记的连接次数。 */
    public void connected() { registry.counter("lisops.agent.connections.opened").increment(); }
    /**
     * 注册活动连接数量的实时测量函数。
     *
     * @param <T> 被观测连接集合或状态容器的类型
     * @param connections 持有当前连接集合的被观测对象，指标通过测量函数读取其状态
     * @param measurement 从当前被观测对象计算活动连接数量的函数
     */
    public <T> void connections(T connections, ToDoubleFunction<T> measurement) {
        registry.gauge("lisops.agent.connections.active", connections, measurement);
    }
}
