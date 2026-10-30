package io.lisops.agentgateway.protocol;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.time.Duration;

/** 按请求标识关联异步探测响应，限制待响应数量并在超时或关闭时回收。 */
public final class CorrelationRegistry {
    private final ConcurrentHashMap<String, Pending> waiting = new ConcurrentHashMap<>();
    /**
     * 登记待响应请求；最多保留 128 项，五秒超时后自动移除。
     *
     * @param messageId 当前协议消息或待响应请求的唯一标识
     * @return 与消息标识绑定的响应 future，五秒未完成则以超时失败并回收登记
     * @throws ProtocolFailure 等待项已达到 128 个，或同一消息标识仍被占用
     */
    public synchronized CompletableFuture<AgentEnvelope> request(String messageId) {
        return request(messageId, "PROBE_RESPONSE", Duration.ofSeconds(5));
    }

    /**
     * 为明确的响应类型建立有界等待，阻止不同业务借用同一关联完成请求。
     * @param messageId 本次请求的稳定标识
     * @param responseType 允许完成请求的唯一消息类型
     * @param timeout 距业务期限的剩余等待时间，最大十秒
     * @return 到期、取消或完成时自动回收的等待结果
     * @throws ProtocolFailure 数量、标识或期限违反约束
     */
    public synchronized CompletableFuture<AgentEnvelope> request(String messageId, String responseType, Duration timeout) {
        if (timeout.isNegative() || timeout.isZero() || timeout.compareTo(Duration.ofSeconds(10)) > 0)
            throw new ProtocolFailure("INVALID_DEADLINE");
        if (waiting.size() >= 128) throw new ProtocolFailure("REQUEST_CAPACITY");
        var response = new CompletableFuture<AgentEnvelope>();
        var pending = new Pending(responseType, response);
        if (waiting.putIfAbsent(messageId, pending) != null) throw new ProtocolFailure("MESSAGE_CONFLICT");
        // 比较删除只回收本次 future，避免超时回调误删之后复用同标识的新请求。
        response.orTimeout(Math.max(1, timeout.toMillis()), TimeUnit.MILLISECONDS)
                .whenComplete((ignored, failure) -> waiting.remove(messageId, pending));
        return response;
    }
    /**
     * 根据 correlationId 完成对应等待项；未知关联标识作为协议错误拒绝。
     *
     * @param envelope 待校验或关联的探针协议九字段信封
     * @throws ProtocolFailure 响应没有匹配的当前等待请求
     */
    public void complete(AgentEnvelope envelope) {
        var pending = envelope.correlationId() == null ? null : waiting.get(envelope.correlationId());
        if (pending == null || !pending.responseType().equals(envelope.type())) throw new ProtocolFailure("UNKNOWN_CORRELATION");
        if (waiting.remove(envelope.correlationId(), pending)) pending.future().complete(envelope);
    }
    /** 使全部等待项以连接关闭失败并清空，避免调用方无限等待。 */
    public synchronized void close() {
        waiting.values().forEach(pending -> pending.future().completeExceptionally(new ProtocolFailure("CONNECTION_CLOSED")));
        waiting.clear();
    }
    /**
     * 返回当前待响应数量，供资源边界检查使用。
     *
     * @return 当前仍在等待响应的登记项数量
     */
    public int size() { return waiting.size(); }

    /**
     * 每个等待项同时保存业务类型和结果，类型不能由响应自行决定。
     * @param responseType 请求登记时冻结的响应类型
     * @param future 受期限约束的响应结果
     */
    private record Pending(String responseType, CompletableFuture<AgentEnvelope> future) {}
}
