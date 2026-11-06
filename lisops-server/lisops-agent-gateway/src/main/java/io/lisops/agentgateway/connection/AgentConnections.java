package io.lisops.agentgateway.connection;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.lisops.agentgateway.auth.AgentControlClient;
import io.lisops.agentgateway.auth.AgentCredentialVerifier.AuthenticatedConnection;
import io.lisops.agentgateway.evidence.EvidenceRequestGuard;
import io.lisops.agentgateway.protocol.AgentEnvelope;
import io.lisops.agentgateway.protocol.ProtocolFailure;
import io.lisops.agentgateway.task.TaskReportRelay;
import io.lisops.foundation.http.ApiException;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.WebSocketSession;

/** 维护本实例探针会话，协调控制面身份、Redis 租约和异步探测生命周期。 */
@Component
public final class AgentConnections {
    private final ConcurrentHashMap<String, AgentSession> sessions = new ConcurrentHashMap<>();
    private final AgentControlClient control;
    private final RouteLeaseRepository routes;
    private final ObjectMapper json;
    private final GatewayMetrics metrics;
    private final TaskReportRelay taskReports;
    private final ExecutorService validations = Executors.newVirtualThreadPerTaskExecutor();
    // 采集传输允许慢依赖，但不能占用套接字接收线程或无限创建后台任务。
    private final ThreadPoolExecutor transfers = new ThreadPoolExecutor(4, 4, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(32), Thread.ofPlatform().name("agent-metric-transfer-", 0).factory(),
            new ThreadPoolExecutor.AbortPolicy());

    /**
     * 注入控制面、路由、序列化及指标组件，并注册活动会话数量指标。
     *
     * @param control 调用控制面探针内部身份及连接接口的客户端
     * @param routes 提供共享连接路由与原子租约操作的仓库
     * @param json 项目使用的 JSON 编码器；严格边界按需复制配置
     * @param metrics 探针连接、心跳及固定拒绝原因的指标出口
     * @param taskReports 按顺序提交任务事实并等待持久结果确认的有界转发器
     */
    public AgentConnections(AgentControlClient control, RouteLeaseRepository routes, ObjectMapper json, GatewayMetrics metrics,
                            TaskReportRelay taskReports) {
        this.control = control; this.routes = routes; this.json = json; this.metrics = metrics;
        this.taskReports = taskReports;
        metrics.connections(sessions, Map::size);
    }

    /**
     * 登记新会话，双重校验控制面身份后发送 READY，并关闭同探针较旧的本地连接。
     *
     * @param socket 当前 WebSocket 连接，归属身份已由握手层建立
     * @param authentication 握手已验证的连接身份及仅在内存保存的凭据
     * @throws IOException READY 消息序列化或底层套接字发送失败
     */
    public void open(WebSocketSession socket, AuthenticatedConnection authentication) throws IOException {
        var connection = new AgentSession(socket, authentication.route(), authentication.credential(), json);
        sessions.put(socket.getId(), connection);
        // 控制面代次可能在 Redis 登记前后被另一网关推进，两侧都验证才能安全发出 READY。
        if (!control.valid(connection.route(), connection.credential())) { terminate(socket.getId(), "STALE_EPOCH"); return; }
        if (!routes.register(connection.route())) { terminate(socket.getId(), "STALE_EPOCH"); return; }
        if (!control.valid(connection.route(), connection.credential())) { terminate(socket.getId(), "STALE_EPOCH"); return; }
        connection.send("CONNECTION_READY", null, json.valueToTree(Map.of("heartbeatSeconds", 10,
                "recoveryGeneration", connection.route().recoveryGeneration())));
        metrics.connected();
        sessions.forEach((socketId, previous) -> {
            if (!socketId.equals(socket.getId()) && previous.route().agentId().equals(connection.route().agentId())
                    && Long.parseLong(previous.route().epoch()) < Long.parseLong(connection.route().epoch()))
                terminate(socketId, "CONNECTION_REPLACED");
        });
    }

    /**
     * 取得仍可用的本地会话；已移除或关闭时抛出协议错误。
     *
     * @param socketId 本实例 WebSocket 会话的唯一标识
     * @return 仍处于活动状态的指定本地会话，不会以 null 表示已关闭
     * @throws ProtocolFailure 指定套接字不存在或本地会话已经关闭
     */
    public AgentSession session(String socketId) {
        AgentSession connection = sessions.get(socketId);
        if (connection == null || !connection.active()) throw new ProtocolFailure("CONNECTION_CLOSED");
        return connection;
    }

    /**
     * 先验证当前路由和连接内防重放约束，再分派心跳或探测响应。
     *
     * @param socketId 本实例 WebSocket 会话的唯一标识
     * @param envelope 待校验或关联的探针协议九字段信封
     * @param serialized 需要严格解析或计算消息摘要的 JSON 原文
     * @throws IOException 处理有效消息时向套接字写回响应失败
     * @throws ProtocolFailure 连接路由已过时，或消息类型、身份和防重放规则不符合契约
     */
    public void receive(String socketId, AgentEnvelope envelope, String serialized) throws IOException {
        AgentSession connection = session(socketId);
        if (!routes.isCurrent(connection.route())) throw new ProtocolFailure("STALE_EPOCH");
        connection.accept(envelope, serialized);
        switch (envelope.type()) {
            case "HEARTBEAT" -> heartbeat(connection, envelope);
            case "PROBE_RESPONSE", "EVIDENCE_RESPONSE" -> connection.correlations().complete(envelope);
            case "METRICS_BATCH", "METRICS_DISCARD" -> scheduleTransfer(connection, envelope);
            case "TASK_ACK", "TASK_OUTPUT", "TASK_RESULT" -> taskReports.submit(connection, envelope);
            default -> throw new ProtocolFailure("UNSUPPORTED_TYPE");
        }
    }

    /**
     * 复核实际凭据、主机和完整路由后写入受控命令，写入成功不代表进程已经启动。
     * @param expected 权威领取绑定的精确连接
     * @param claim 已校验的领取响应
     * @return 仅表示套接字已写入的内部回执
     */
    public JsonNode dispatchTask(AgentRoute expected, JsonNode claim) {
        AgentSession connection = sessions.values().stream().filter(candidate -> sameConnection(candidate.route(), expected)
                        && candidate.route().gatewayId().equals(expected.gatewayId()))
                .findFirst().orElseThrow(AgentConnections::offline);
        JsonNode dispatch = claim.path("dispatch");
        JsonNode authenticated = control.authenticate(expected.agentId(), connection.credential());
        if (!connection.active() || !routes.isCurrent(expected) || !control.valid(expected, connection.credential())
                || !authenticated.path("hostId").asText().equals(dispatch.path("hostId").asText())
                || !expected.recoveryGeneration().equals(dispatch.path("recoveryGeneration").asText())) throw offline();
        boolean cancel = claim.path("cancel").booleanValue();
        JsonNode payload = cancel ? json.createObjectNode().setAll(java.util.Map.of("taskId", dispatch.path("taskId"),
                "attempt", dispatch.path("attempt"), "commandHash", dispatch.path("commandHash"))) : dispatch;
        try { connection.send(cancel ? "TASK_CANCEL" : "TASK_DISPATCH", null, payload); }
        catch (IOException failed) { throw offline(); }
        return json.createObjectNode().put("sent", true);
    }

    /**
     * 仅安排有界指标转发；忙时不发成功回执，原点仍保留在探针持久队列。
     * @param connection 当前可信连接
     * @param envelope 已严格校验的采集消息
     */
    private void scheduleTransfer(AgentSession connection, AgentEnvelope envelope) {
        if (!connection.beginMetrics()) { metrics.rejected("METRICS_BACKPRESSURE"); return; }
        try { transfers.execute(() -> transfer(connection, envelope)); }
        catch (RejectedExecutionException full) { connection.endMetrics(); metrics.rejected("METRICS_BACKPRESSURE"); }
    }

    /**
     * 在独立工人中转交采样，只有控制面明确提交后才向同一当前连接发出回执。
     * @param connection 发起消息的原始连接
     * @param envelope 输入批次或丢弃摘要
     */
    private void transfer(AgentSession connection, AgentEnvelope envelope) {
        try {
            if (!connection.active() || !routes.isCurrent(connection.route())) return;
            boolean discard = "METRICS_DISCARD".equals(envelope.type());
            JsonNode receipt = discard ? control.metricDiscard(connection.route(), connection.credential(), envelope.payload(), envelope.messageId())
                    : control.metricBatch(connection.route(), connection.credential(), envelope.payload(), envelope.messageId());
            if (!connection.active() || !routes.isCurrent(connection.route())
                    || !control.valid(connection.route(), connection.credential())) return;
            if (discard) {
                if (!receipt.path("received").asBoolean(false)) return;
                connection.send("METRICS_DISCARD_ACK", envelope.messageId(), json.valueToTree(Map.of(
                        "spoolGeneration", envelope.payload().path("spoolGeneration").asText(),
                        "lossSeq", envelope.payload().path("lossSeq").longValue())));
            } else connection.send("METRICS_ACK", envelope.messageId(), receipt);
        } catch (ApiException | IOException | ProtocolFailure failed) { metrics.rejected("METRICS_TRANSFER_UNAVAILABLE"); }
        finally { connection.endMetrics(); }
    }

    /**
     * 将有限类型诊断请求发给当前探针，按业务期限等待并重新验证身份与来源。
     * @param expected 必须精确匹配的连接路由
     * @param request 控制面从可信用户会话签发的类型化请求
     * @return 已验证当前代次、关联和接收时间的诊断响应
     * @throws ApiException 探针离线、期限失效、身份或响应绑定错误
     */
    public JsonNode evidence(AgentRoute expected, JsonNode request) {
        Instant deadline = EvidenceRequestGuard.validate(request);
        AgentSession connection = evidenceConnection(expected, request);
        if (!connection.beginEvidence()) throw new ApiException("EVIDENCE_BUSY", "当前探针已有诊断请求", HttpStatus.TOO_MANY_REQUESTS);
        try { return awaitEvidence(connection, request, deadline); }
        catch (IOException | ExecutionException | ProtocolFailure failed) { throw offline(); }
        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw offline(); }
        finally { connection.endEvidence(); }
    }

    /**
     * 将内部可信授权绑定到当前实际会话，连接世代或主机不符时拒绝分派。
     * @param expected 共享存储确认的目标路由
     * @param request 已完成结构校验的内部请求
     * @return 已验证身份但尚未占用诊断名额的会话
     * @throws ApiException 目标离线或请求身份失效
     */
    private AgentSession evidenceConnection(AgentRoute expected, JsonNode request) {
        AgentSession connection = sessions.values().stream().filter(candidate -> sameConnection(candidate.route(), expected))
                .findFirst().orElseThrow(AgentConnections::offline);
        JsonNode identity = control.authenticate(expected.agentId(), connection.credential());
        if (!routes.isCurrent(expected) || !control.valid(expected, connection.credential())
                || !expected.agentId().equals(request.path("agentId").asText())
                || !identity.path("hostId").asText().equals(request.path("hostId").asText())
                || !expected.epoch().equals(request.path("connectionEpoch").asText())
                || !expected.recoveryGeneration().equals(request.path("authorization").path("recoveryGeneration").asText())) throw offline();
        return connection;
    }

    /**
     * 等待唯一关联响应，取消或任何失败都必须回收等待项。
     * @param connection 已持有诊断名额的会话
     * @param request 带稳定关联标识的可信请求
     * @param deadline 原始业务期限
     * @return 交付前重新验证的证据响应
     * @throws IOException 套接字发送失败
     * @throws ExecutionException 响应超时或连接关闭
     * @throws InterruptedException 调用线程被取消
     * @throws ProtocolFailure 剩余期限或响应协议非法
     */
    private JsonNode awaitEvidence(AgentSession connection, JsonNode request, Instant deadline)
            throws IOException, ExecutionException, InterruptedException {
        String messageId = request.path("correlationId").asText();
        var response = connection.correlations().request(messageId, "EVIDENCE_RESPONSE", Duration.between(Instant.now(), deadline));
        try {
            connection.sendIdentified(new AgentSession.Outgoing(messageId, "EVIDENCE_REQUEST", null, request));
            AgentEnvelope envelope = response.get();
            Instant receivedAt = Instant.now();
            if (!receivedAt.isBefore(deadline) || !routes.isCurrent(connection.route())
                    || !control.valid(connection.route(), connection.credential())
                    || !request.path("hostId").equals(envelope.payload().path("hostId"))
                    || !request.path("evidenceType").equals(envelope.payload().path("evidenceType"))) throw offline();
            return probeResponse(envelope, receivedAt);
        } finally { response.cancel(false); }
    }

    /**
     * 续期当前路由并提交控制面有效心跳，仅在被接受后发送回执。
     *
     * @param connection 当前已建立且携带独立协议窗口的探针会话
     * @param envelope 待校验或关联的探针协议九字段信封
     * @throws IOException 发送有效心跳回执失败
     * @throws ProtocolFailure 共享租约或控制面拒绝当前代次，或回执缺少有效平台时间
     */
    private void heartbeat(AgentSession connection, AgentEnvelope envelope) throws IOException {
        AgentRoute renewed = connection.route().renewed(Instant.now());
        if (!routes.renew(renewed)) throw new ProtocolFailure("STALE_EPOCH");
        JsonNode receipt = control.heartbeat(renewed, envelope.payload(), envelope.messageId());
        if (!receipt.path("accepted").asBoolean(false)) throw new ProtocolFailure("STALE_EPOCH");
        String receivedAt = receipt.path("lastValidHeartbeatAt").asText("");
        try { Instant.parse(receivedAt); }
        catch (java.time.format.DateTimeParseException invalid) { throw new ProtocolFailure("CONTROL_UNAVAILABLE"); }
        connection.send("HEARTBEAT_ACK", envelope.messageId(), json.valueToTree(Map.of("receivedAt", receivedAt)));
        metrics.heartbeat();
    }

    /**
     * 向指定当前连接发送随机挑战，响应后重新验证身份、路由及 nonce 才返回。
     *
     * @param expected 需要精确匹配网关、连接、代次和恢复世代的路由身份
     * @param nonce 与本次探测响应绑定的随机挑战文本
     * @return 已再次确认身份、路由及随机挑战的探测结果，不为 null
     * @throws ApiException 连接离线、身份或路由改变、随机挑战不匹配，或等待及发送失败
     */
    public JsonNode probe(AgentRoute expected, String nonce) {
        AgentSession connection = sessions.values().stream().filter(candidate -> sameConnection(candidate.route(), expected))
                .findFirst().orElseThrow(AgentConnections::offline);
        if (!routes.isCurrent(expected) || !control.valid(expected, connection.credential())) throw offline();
        String messageId = UUID.randomUUID().toString();
        var response = connection.correlations().request(messageId);
        try {
            connection.sendIdentified(new AgentSession.Outgoing(messageId, "PROBE_REQUEST", null, json.valueToTree(Map.of("nonce", nonce))));
            AgentEnvelope envelope = response.get();
            // 等待响应期间可能发生轮换、吊销或新代次分配；消息已到达也不能省略权威身份复核。
            if (!routes.isCurrent(expected) || !control.valid(expected, connection.credential())
                    || !nonce.equals(envelope.payload().path("nonce").asText())) throw offline();
            return probeResponse(envelope, Instant.now());
        } catch (IOException | ExecutionException failed) { response.cancel(false); throw offline(); }
        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); response.cancel(false); throw offline(); }
    }

    /**
     * 将验证后的探测载荷与平台接收时间组装成内部响应。
     *
     * @param envelope 待校验或关联的探针协议九字段信封
     * @param receivedAt 平台实际收到有效消息的时间
     * @return 附带探针、代次、关联标识及平台接收时间的探测 JSON 对象
     */
    private JsonNode probeResponse(AgentEnvelope envelope, Instant receivedAt) {
        var response = json.createObjectNode();
        response.put("agentId", envelope.agentId()); response.put("connectionEpoch", envelope.connectionEpoch());
        response.put("correlationId", envelope.correlationId()); response.put("receivedAt", receivedAt.toString());
        envelope.payload().fields().forEachRemaining(field -> response.set(field.getKey(), field.getValue()));
        return response;
    }

    /**
     * 幂等移除会话并释放套接字、路由和控制面连接状态，逐项记录清理失败。
     *
     * @param socketId 本实例 WebSocket 会话的唯一标识
     * @param reason 固定且可安全用于指标或关闭帧的原因码
     */
    public void terminate(String socketId, String reason) {
        AgentSession connection = sessions.remove(socketId);
        if (connection == null) return;
        try { connection.close(reason); }
        catch (IOException failed) { metrics.rejected("CLOSE_IO_FAILURE"); }
        try { routes.release(connection.route()); }
        catch (ApiException unavailable) { metrics.rejected("ROUTE_CLEANUP_UNAVAILABLE"); }
        try { control.closed(connection.route(), reason); }
        catch (ApiException unavailable) { metrics.rejected("CONTROL_CLEANUP_UNAVAILABLE"); }
    }

    /** 定时为尚未执行校验的连接安排身份检查，避免同一会话重复并发校验。 */
    @Scheduled(fixedDelay = 5000)
    public void validateConnections() {
        sessions.forEach((socketId, connection) -> {
            if (connection.beginValidation()) validations.execute(() -> validate(socketId, connection));
        });
    }

    /**
     * 复核租约与控制面身份；失效或依赖不可用时关闭连接并释放校验标记。
     *
     * @param socketId 本实例 WebSocket 会话的唯一标识
     * @param connection 当前已建立且携带独立协议窗口的探针会话
     */
    private void validate(String socketId, AgentSession connection) {
        try {
            if (!routes.isCurrent(connection.route()) || !control.valid(connection.route(), connection.credential()))
                terminate(socketId, "IDENTITY_INVALID");
        } catch (ApiException unavailable) { terminate(socketId, "DEPENDENCY_UNAVAILABLE"); }
        finally { connection.endValidation(); }
    }

    /**
     * 比较探针、连接、代次及恢复世代，防止请求误投到替代连接。
     *
     * @param first 比较中的第一条完整连接路由
     * @param second 比较中的第二条完整连接路由
     * @return 两条路由属于同一探针、连接、代次及恢复世代时为 true
     */
    private static boolean sameConnection(AgentRoute first, AgentRoute second) {
        return first.agentId().equals(second.agentId()) && first.connectionId().equals(second.connectionId())
                && first.epoch().equals(second.epoch()) && first.recoveryGeneration().equals(second.recoveryGeneration());
    }
    /**
     * 创建统一离线错误，隐藏依赖和连接内部细节。
     *
     * @return 固定 AGENT_OFFLINE 冲突异常，尚未抛出
     */
    private static ApiException offline() { return new ApiException("AGENT_OFFLINE", "探针当前离线或连接正在恢复", HttpStatus.CONFLICT); }
    /** 并行关闭全部会话并限时等待资源释放，超时或中断后停止剩余任务。 */
    @PreDestroy public void close() {
        transfers.shutdownNow();
        sessions.keySet().forEach(socketId -> validations.execute(() -> terminate(socketId, "GATEWAY_SHUTDOWN")));
        validations.shutdown();
        try { if (!validations.awaitTermination(9, TimeUnit.SECONDS)) validations.shutdownNow(); }
        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); validations.shutdownNow(); }
    }
}
