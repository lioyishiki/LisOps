package io.lisops.agentgateway.connection;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.lisops.agentgateway.protocol.AgentEnvelope;
import io.lisops.agentgateway.protocol.CorrelationRegistry;
import io.lisops.agentgateway.protocol.FrameSizeGuard;
import io.lisops.agentgateway.protocol.MessageDeduplicator;
import io.lisops.agentgateway.protocol.ProtocolFailure;
import io.lisops.agentgateway.protocol.SequenceWindow;
import io.lisops.agentgateway.protocol.VersionRouter;
import java.io.IOException;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

/** 封装单条套接字的协议窗口、分片缓冲、发送序号与待响应资源。 */
public final class AgentSession {
    private final WebSocketSession socket;
    private final AgentRoute route;
    private final String credential;
    private final ObjectMapper json;
    private final SequenceWindow incoming = new SequenceWindow();
    private final MessageDeduplicator deduplication = new MessageDeduplicator();
    private final FrameSizeGuard fragments = new FrameSizeGuard();
    private final CorrelationRegistry correlations = new CorrelationRegistry();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicBoolean validating = new AtomicBoolean();
    private long outgoingSequence;

    /** 绑定已鉴权套接字、连接租约、内存凭据和序列化器。 */
    public AgentSession(WebSocketSession socket, AgentRoute route, String credential, ObjectMapper json) {
        this.socket = socket; this.route = route; this.credential = credential; this.json = json;
    }
    /** 返回该会话不可变的连接归属，用于身份和租约栅栏校验。 */
    public AgentRoute route() { return route; }
    /** 取得仅供控制面复核使用的内存凭据，不应写入日志或公开响应。 */
    public String credential() { return credential; }
    /** 取得本连接的请求响应登记表，保证关联状态不跨连接复用。 */
    public CorrelationRegistry correlations() { return correlations; }
    /** 原子占用当前会话的校验任务名额，已关闭或正在校验时返回失败。 */
    public boolean beginValidation() { return !closed.get() && validating.compareAndSet(false, true); }
    /** 释放校验任务标记，允许后续调度继续复核。 */
    public void endValidation() { validating.set(false); }
    /** 同时检查本地关闭状态和底层套接字状态。 */
    public boolean active() { return !closed.get() && socket.isOpen(); }
    /** 串行累计文本分片，并将完整消息交给协议解析器。 */
    public synchronized String frame(TextMessage frame) { return fragments.append(frame.getPayload(), frame.isLast()); }

    /** 校验探针及连接代次后执行消息去重和序号推进。 */
    public synchronized void accept(AgentEnvelope envelope, String serialized) {
        if (!route.agentId().equals(envelope.agentId()) || !route.epoch().equals(Long.toString(envelope.connectionEpoch())))
            throw new ProtocolFailure("STALE_EPOCH");
        deduplication.accept(envelope.messageId(), serialized);
        incoming.accept(envelope.sequence());
    }

    /** 生成消息标识并发送协议消息，返回标识以便关联响应。 */
    public synchronized String send(String type, String correlationId, JsonNode payload) throws IOException {
        return sendIdentified(new Outgoing(UUID.randomUUID().toString(), type, correlationId, payload));
    }
    /** 串行分配出站序号并发送信封；连接关闭或序号耗尽时拒绝继续发送。 */
    public synchronized String sendIdentified(Outgoing message) throws IOException {
        if (!active() || outgoingSequence == VersionRouter.MAX_INTEGER) throw new ProtocolFailure("CONNECTION_CLOSED");
        var envelope = new AgentEnvelope(1, message.messageId(), route.agentId(), Long.parseLong(route.epoch()),
                ++outgoingSequence, message.correlationId(), message.type(), Instant.now().toString(), message.payload());
        socket.sendMessage(new TextMessage(json.writeValueAsBytes(envelope)));
        return message.messageId();
    }

    /** 仅执行一次关闭，先失败全部等待请求并清缓冲，再发送稳定关闭码。 */
    public void close(String reason) throws IOException {
        if (!closed.compareAndSet(false, true)) return;
        // 先唤醒所有等待者并丢弃未完成分片，不能把这些状态带入下一条连接。
        correlations.close();
        synchronized (this) { fragments.clear(); }
        if (socket.isOpen()) socket.close(new CloseStatus("FRAME_TOO_LARGE".equals(reason) ? 1009 : 1008, reason));
    }
    /** 待发送消息的业务字段；连接身份、时间及序号由会话统一补齐。 */
    public record Outgoing(String messageId, String type, String correlationId, JsonNode payload) {}
}
