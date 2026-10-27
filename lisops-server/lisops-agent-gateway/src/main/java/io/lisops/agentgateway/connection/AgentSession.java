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
    private final AtomicBoolean metricsInFlight = new AtomicBoolean();
    private final AtomicBoolean evidenceInFlight = new AtomicBoolean();
    private long outgoingSequence;

    /**
     * 绑定已鉴权套接字、连接租约、内存凭据和序列化器。
     *
     * @param socket 当前 WebSocket 连接，归属身份已由握手层建立
     * @param route 需要验证或维护的完整连接租约
     * @param credential 仅供服务端身份复核的探针长期凭据，禁止记录或公开
     * @param json 项目使用的 JSON 编码器；严格边界按需复制配置
     */
    public AgentSession(WebSocketSession socket, AgentRoute route, String credential, ObjectMapper json) {
        this.socket = socket; this.route = route; this.credential = credential; this.json = json;
    }
    /**
     * 返回该会话不可变的连接归属，用于身份和租约栅栏校验。
     *
     * @return 会话绑定的不可变路由身份
     */
    public AgentRoute route() { return route; }
    /**
     * 取得仅供控制面复核使用的内存凭据，不应写入日志或公开响应。
     *
     * @return 仅用于控制面复核的内存长期凭据，不得公开或记录
     */
    public String credential() { return credential; }
    /**
     * 取得本连接的请求响应登记表，保证关联状态不跨连接复用。
     *
     * @return 本连接独立持有的请求响应关联表
     */
    public CorrelationRegistry correlations() { return correlations; }
    /**
     * 原子占用当前会话的校验任务名额，已关闭或正在校验时返回失败。
     *
     * @return 本次成功占用校验名额时为 true；已关闭或已有校验时为 false
     */
    public boolean beginValidation() { return !closed.get() && validating.compareAndSet(false, true); }
    /** 释放校验任务标记，允许后续调度继续复核。 */
    public void endValidation() { validating.set(false); }
    /**
     * 同时检查本地关闭状态和底层套接字状态。
     *
     * @return 本地未标记关闭且底层套接字仍打开时为 true
     */
    public boolean active() { return !closed.get() && socket.isOpen(); }

    /**
     * 占用当前连接的单个指标转发名额，避免积压占满心跳处理线程。
     * @return 当前活动连接成功占用时为 true
     */
    public boolean beginMetrics() { return active() && metricsInFlight.compareAndSet(false, true); }
    /** 释放指标转发名额，失败批次仍由探针持久队列重传。 */
    public void endMetrics() { metricsInFlight.set(false); }
    /**
     * 限制一条连接同时只有一个诊断采集请求。
     * @return 成功占用时为 true
     */
    public boolean beginEvidence() { return active() && evidenceInFlight.compareAndSet(false, true); }
    /** 释放诊断请求名额，超时和异常路径同样必须调用。 */
    public void endEvidence() { evidenceInFlight.set(false); }
    /**
     * 串行累计文本分片，并将完整消息交给协议解析器。
     *
     * @param frame 当前收到的 WebSocket 文本帧，可能尚非消息末帧
     * @return 收齐末分片后的完整文本；消息尚未结束时为 null
     */
    public synchronized String frame(TextMessage frame) { return fragments.append(frame.getPayload(), frame.isLast()); }

    /**
     * 校验探针及连接代次后执行消息去重和序号推进。
     *
     * @param envelope 待校验或关联的探针协议九字段信封
     * @param serialized 需要严格解析或计算消息摘要的 JSON 原文
     * @throws ProtocolFailure 探针身份、连接代次、消息标识或序列检查失败
     */
    public synchronized void accept(AgentEnvelope envelope, String serialized) {
        if (!route.agentId().equals(envelope.agentId()) || !route.epoch().equals(Long.toString(envelope.connectionEpoch())))
            throw new ProtocolFailure("STALE_EPOCH");
        deduplication.accept(envelope.messageId(), serialized);
        incoming.accept(envelope.sequence());
    }

    /**
     * 生成消息标识并发送协议消息，返回标识以便关联响应。
     *
     * @param type 当前要发送的协议消息类型
     * @param correlationId 需要响应的原请求标识，无关联关系时为 null
     * @param payload 符合当前消息类型契约的 JSON 载荷
     * @return 已发送信封的消息标识，用于后续响应关联
     * @throws IOException 协议信封序列化或底层套接字发送失败
     */
    public synchronized String send(String type, String correlationId, JsonNode payload) throws IOException {
        return sendIdentified(new Outgoing(UUID.randomUUID().toString(), type, correlationId, payload));
    }
    /**
     * 串行分配出站序号并发送信封；连接关闭或序号耗尽时拒绝继续发送。
     *
     * @param message 只包含业务字段的待发消息，连接身份和序号由会话补齐
     * @return 实际发送的消息标识，与传入 Outgoing 标识一致
     * @throws IOException 协议信封序列化或底层套接字发送失败
     * @throws ProtocolFailure 连接不可用或出站序列已经达到协议安全上限
     */
    public synchronized String sendIdentified(Outgoing message) throws IOException {
        if (!active() || outgoingSequence == VersionRouter.MAX_INTEGER) throw new ProtocolFailure("CONNECTION_CLOSED");
        var envelope = new AgentEnvelope(1, message.messageId(), route.agentId(), Long.parseLong(route.epoch()),
                ++outgoingSequence, message.correlationId(), message.type(), Instant.now().toString(), message.payload());
        byte[] encoded = json.writeValueAsBytes(envelope);
        if (encoded.length > FrameSizeGuard.MAX_BYTES) throw new ProtocolFailure("FRAME_TOO_LARGE");
        socket.sendMessage(new TextMessage(encoded));
        return message.messageId();
    }

    /**
     * 仅执行一次关闭，先失败全部等待请求并清缓冲，再发送稳定关闭码。
     *
     * @param reason 固定且可安全用于指标或关闭帧的原因码
     * @throws IOException 向尚未关闭的套接字发送关闭帧失败
     */
    public void close(String reason) throws IOException {
        if (!closed.compareAndSet(false, true)) return;
        // 先唤醒所有等待者并丢弃未完成分片，不能把这些状态带入下一条连接。
        correlations.close();
        synchronized (this) { fragments.clear(); }
        if (socket.isOpen()) socket.close(new CloseStatus("FRAME_TOO_LARGE".equals(reason) ? 1009 : 1008, reason));
    }
    /**
     * 待发送消息的业务字段；连接身份、时间及序号由会话统一补齐。
     *
     * @param messageId 当前协议消息或待响应请求的唯一标识
     * @param type 需要发送的协议消息类型
     * @param correlationId 需要响应的原请求标识，无关联关系时为 null
     * @param payload 符合协议消息类型的 JSON 载荷
     */
    public record Outgoing(String messageId, String type, String correlationId, JsonNode payload) {}
}
