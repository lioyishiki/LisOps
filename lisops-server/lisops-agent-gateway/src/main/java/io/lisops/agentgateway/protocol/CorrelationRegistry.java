package io.lisops.agentgateway.protocol;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/** 按请求标识关联异步探测响应，限制待响应数量并在超时或关闭时回收。 */
public final class CorrelationRegistry {
    private final ConcurrentHashMap<String, CompletableFuture<AgentEnvelope>> waiting = new ConcurrentHashMap<>();
    /**
     * 登记待响应请求；最多保留 128 项，五秒超时后自动移除。
     *
     * @param messageId 当前协议消息或待响应请求的唯一标识
     * @return 与消息标识绑定的响应 future，五秒未完成则以超时失败并回收登记
     * @throws ProtocolFailure 等待项已达到 128 个，或同一消息标识仍被占用
     */
    public synchronized CompletableFuture<AgentEnvelope> request(String messageId) {
        if (waiting.size() >= 128) throw new ProtocolFailure("REQUEST_CAPACITY");
        var response = new CompletableFuture<AgentEnvelope>();
        if (waiting.putIfAbsent(messageId, response) != null) throw new ProtocolFailure("MESSAGE_CONFLICT");
        // 比较删除只回收本次 future，避免超时回调误删之后复用同标识的新请求。
        response.orTimeout(5, TimeUnit.SECONDS).whenComplete((ignored, failure) -> waiting.remove(messageId, response));
        return response;
    }
    /**
     * 根据 correlationId 完成对应等待项；未知关联标识作为协议错误拒绝。
     *
     * @param envelope 待校验或关联的探针协议九字段信封
     * @throws ProtocolFailure 响应没有匹配的当前等待请求
     */
    public void complete(AgentEnvelope envelope) {
        var response = envelope.correlationId() == null ? null : waiting.remove(envelope.correlationId());
        if (response == null) throw new ProtocolFailure("UNKNOWN_CORRELATION");
        response.complete(envelope);
    }
    /** 使全部等待项以连接关闭失败并清空，避免调用方无限等待。 */
    public synchronized void close() {
        waiting.values().forEach(response -> response.completeExceptionally(new ProtocolFailure("CONNECTION_CLOSED")));
        waiting.clear();
    }
    /**
     * 返回当前待响应数量，供资源边界检查使用。
     *
     * @return 当前仍在等待响应的登记项数量
     */
    public int size() { return waiting.size(); }
}
