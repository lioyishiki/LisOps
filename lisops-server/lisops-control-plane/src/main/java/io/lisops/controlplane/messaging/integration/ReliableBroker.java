package io.lisops.controlplane.messaging.integration;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.lisops.contracts.EntityId;
import io.lisops.foundation.config.RuntimeProperties;
import io.lisops.foundation.http.BoundedHttpTransport;
import io.lisops.foundation.integration.DependencyProperties;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Set;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import okhttp3.Credentials;
import okhttp3.Request;
import org.springframework.amqp.AmqpException;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitOperations;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.rabbit.connection.RabbitUtils;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** 使用 Spring AMQP 关联确认联合裁决路由结果，业务发布历史仍由 outbox 持久保存。 */
@Component
public class ReliableBroker {
    /** 固定业务目的地，调用方不能指定任意交换器或路由。 */
    public enum Destination {
        ALERTS(".alerts", "alert"), TASKS(".tasks", "execute");
        private final String suffix;
        private final String routingKey;
        /** 绑定固定业务拓扑。 */
        Destination(String suffix,String routingKey) { this.suffix=suffix; this.routingKey=routingKey; }
    }
    /** 一次网络发送的不可变关联，稳定event与独立attempt不能混用。 */
    public record Pending(EntityId eventId,EntityId attemptId,String payload,Destination destination) {}
    /** 与当前发送通道绑定的代际与发布序号。 */
    public record Coordinates(UUID generation,long sequence) {}
    private final RabbitTemplate template;
    private final DependencyProperties.Broker configuration;
    private final ObjectMapper json;
    private final String prefix;
    private final URI management;
    private final BoundedHttpTransport http = new BoundedHttpTransport(Duration.ofSeconds(2), Duration.ofSeconds(1), 262144);

    /**
     * 绑定共享官方模板、环境拓扑及受限管理原点。
     *
     * @param runtime 当前运行环境
     * @param dependencies 外部消息身份和期限
     * @param json 管理事实解析器
     * @param template 由 Spring 管理连接、确认与退回的唯一模板
     * @param managementEndpoint 管理 API 原点，空时使用同一 Broker 主机
     * @throws IllegalArgumentException 管理原点非法或不符合 HTTPS 与显式回环规则
     */
    public ReliableBroker(RuntimeProperties runtime, DependencyProperties dependencies, ObjectMapper json,
            RabbitTemplate template, @Value("${lisops.alerts.broker-management-endpoint:}") String managementEndpoint) {
        configuration = dependencies.broker();
        this.json = json;
        this.template = template;
        prefix = "lisops." + runtime.environment();
        String scheme = "local".equals(runtime.environment()) ? "http" : "https";
        management = URI.create(managementEndpoint.isBlank() ? scheme + "://" + configuration.host() + ":15672" : managementEndpoint);
        if (management.getHost() == null || management.getUserInfo() != null || management.getQuery() != null
                || management.getFragment() != null || !Set.of("http", "https").contains(management.getScheme())
                || management.getPort() == 0 || management.getPort() > 65535
                || management.getPath() != null && !Set.of("", "/").contains(management.getPath()))
            throw new IllegalArgumentException("Broker management origin invalid");
        if ("http".equals(management.getScheme()) && !("local".equals(runtime.environment())
                && Set.of("localhost", "127.0.0.1", "::1", "[::1]").contains(management.getHost())))
            throw new IllegalArgumentException("Broker management requires HTTPS outside explicit local loopback");
    }

    /**
     * Broker 路由确认，不代表下游通知事务已经提交。
     *
     * @param published 是否收到未退回的明确 ACK
     * @param returned 是否观察到退回
     * @param confirmed ACK/NACK，尚未明确时为空
     * @param reason 固定结果原因
     */
    public record Outcome(boolean published, boolean returned, Boolean confirmed, String reason) {
        /**
         * 拒绝互相矛盾的发布结果，避免写入错误的已发布事实。
         *
         * @param published 是否已确认路由成功并可记录为已发布
         * @param returned 是否收到无法路由的消息退回
         * @param confirmed 发布确认结果；null 表示尚无确定确认
         * @param reason 稳定裁决原因；成功必须为 ACK_ROUTED
         * @throws IllegalArgumentException 已发布结果同时包含退回、未确认或非成功原因
         */
        public Outcome {
            if (published && (returned || !Boolean.TRUE.equals(confirmed) || !"ACK_ROUTED".equals(reason)))
                throw new IllegalArgumentException("Published requires an unreturned ordered ACK");
        }
    }

    /**
     * 在官方模板的独占通道作用域内先持久化坐标，再发布并等待关联结果。
     *
     * @param pending 已获得数据库租约的事件与发送尝试
     * @param persistCoordinates 发送前持久化实际通道坐标的业务回调
     * @return 明确的联合结果；超时、断线、退回和 NACK 均不算发布成功
     * @throws org.springframework.dao.DataAccessException 持久化发布历史失败
     * @throws IllegalStateException 数据库发布租约已被替换或尝试已经完成
     */
    public Outcome publish(Pending pending, Consumer<Coordinates> persistCoordinates) {
        persistCoordinates.accept(new Coordinates(UUID.randomUUID(), 0));
        try {
            // 首次连接由 RabbitAdmin 声明拓扑；逐次发布不能自动修复被人为移除的绑定。
            template.execute(channel -> channel.isOpen());
            verifyTopology(topology(pending.destination()));
            return template.invoke(operations -> publishOnChannel(operations, pending, persistCoordinates));
        } catch (IOException | AmqpException unavailable) {
            return new Outcome(false, false, null, "CONNECTION_UNCERTAIN");
        }
    }

    /**
     * 使用标准 CorrelationData 读取确认和退回；Spring 保证退回先于对应 future 完成可见。
     *
     * @param operations 当前独占通道的官方操作边界
     * @param pending 当前事件和尝试
     * @param persistCoordinates 坐标持久化回调
     * @return 当前发送的联合结果
     */
    private Outcome publishOnChannel(RabbitOperations operations, Pending pending,
            Consumer<Coordinates> persistCoordinates) {
        Coordinates coordinates = operations.execute(channel -> {
            // 每个尝试结束后由框架物理关闭通道，代际不会随着缓存通道被再次使用。
            RabbitUtils.setPhysicalCloseRequired(channel, true);
            return new Coordinates(UUID.randomUUID(), channel.getNextPublishSeqNo());
        });
        if (coordinates == null || coordinates.sequence() <= 0)
            return new Outcome(false, false, null, "CONFIRM_ASSOCIATION_UNKNOWN");
        persistCoordinates.accept(coordinates);
        var properties = new MessageProperties();
        properties.setContentType("application/json");
        properties.setDeliveryMode(MessageDeliveryMode.PERSISTENT);
        properties.setMessageId(pending.eventId().toString());
        properties.setHeader("publishAttemptId", pending.attemptId().toString());
        var correlation = new CorrelationData(pending.attemptId().toString());
        operations.send(topology(pending.destination()), pending.destination().routingKey, new Message(pending.payload().getBytes(StandardCharsets.UTF_8), properties), correlation);
        try {
            var confirmation = correlation.getFuture().get(5, TimeUnit.SECONDS);
            var returned = correlation.getReturned();
            if (returned != null) {
                var identity = returned.getMessage().getMessageProperties();
                Object attempt = identity.getHeader("publishAttemptId");
                boolean matches = pending.eventId().toString().equals(identity.getMessageId())
                        && pending.attemptId().toString().equals(String.valueOf(attempt));
                return new Outcome(false, true, confirmation.isAck(), matches ? "UNROUTABLE" : "CONFIRM_ASSOCIATION_UNKNOWN");
            }
            if (!confirmation.isAck()) return new Outcome(false, false, false, "NACK");
            // 保留 ACK 后原队列 RPC 屏障；失效通道不能伪装成当前成功。
            operations.execute(channel -> channel.queueDeclarePassive(topology(pending.destination())));
            return new Outcome(true, false, true, "ACK_ROUTED");
        } catch (TimeoutException timeout) {
            return new Outcome(false, correlation.getReturned() != null, null, "CONFIRM_TIMEOUT");
        } catch (ExecutionException unavailable) {
            return new Outcome(false, correlation.getReturned() != null, null, "CONNECTION_UNCERTAIN");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return new Outcome(false, correlation.getReturned() != null, null, "INTERRUPTED");
        }
    }

    /**
     * 检查实际交换器参数及有效策略，禁止 alternate-exchange 掩盖不可路由的 mandatory 消息。
     *
     * @throws IOException 管理请求失败或实际交换器拓扑不符合约定
     */
    private void verifyTopology(String topology) throws IOException {
        var actual = managementJson("/api/exchanges/" + encode(configuration.vhost()) + "/" + encode(topology));
        if (!actual.path("durable").asBoolean() || actual.path("auto_delete").asBoolean() || !"direct".equals(actual.path("type").asText())
                || actual.path("arguments").has("alternate-exchange")
                || actual.path("effective_policy_definition").has("alternate-exchange"))
            throw new IOException("ALERT_TOPOLOGY_ALTERNATE_EXCHANGE_FORBIDDEN");
    }

    /**
     * 以真实管理事实核验持久队列和绑定；发布时继续用 mandatory 处理检查后的竞态。
     *
     * @return 队列持久、绑定存在且交换器策略合法时为 true
     * @throws IOException 管理 API 不可用或拓扑不合法
     * @throws TimeoutException 保留调用方既有消息探测异常合同
     */
    public boolean topologyAvailable(Destination destination) throws IOException, TimeoutException {
        String topology = topology(destination);
        try { template.execute(channel -> channel.isOpen()); }
        catch (AmqpException unavailable) { throw new IOException("ALERT_TOPOLOGY_UNVERIFIED", unavailable); }
        verifyTopology(topology);
        var queue = managementJson("/api/queues/" + encode(configuration.vhost()) + "/" + encode(topology));
        if (!queue.path("durable").asBoolean() || queue.path("exclusive").asBoolean() || queue.path("auto_delete").asBoolean()) return false;
        if (destination==Destination.TASKS && !taskQueuePolicy(queue,topology)) return false;
        var bindings = managementJson("/api/bindings/" + encode(configuration.vhost()) + "/e/" + encode(topology) + "/q/" + encode(topology));
        for (var binding : bindings) if (destination.routingKey.equals(binding.path("routing_key").asText())) return true;
        return false;
    }

    /** 任务队列只允许明确死信目的地，TTL、长度溢出或策略注入不能静默丢弃执行意图。 */
    private static boolean taskQueuePolicy(com.fasterxml.jackson.databind.JsonNode queue,String topology) {
        var arguments=queue.path("arguments");
        if(!topology.concat(".dead").equals(arguments.path("x-dead-letter-exchange").asText())
                ||!"invalid".equals(arguments.path("x-dead-letter-routing-key").asText()))return false;
        Set<String> dropping=Set.of("x-message-ttl","x-expires","x-max-length","x-max-length-bytes","x-overflow");
        for(String key:dropping)if(arguments.has(key))return false;
        for(String source:List.of("effective_policy_definition","operator_policy_definition")) {
            var policy=queue.path(source);
            for(String key:List.of("message-ttl","expires","max-length","max-length-bytes","overflow","alternate-exchange"))if(policy.has(key))return false;
            if(policy.has("dead-letter-exchange")&&!topology.concat(".dead").equals(policy.path("dead-letter-exchange").asText()))return false;
            if(policy.has("dead-letter-routing-key")&&!"invalid".equals(policy.path("dead-letter-routing-key").asText()))return false;
        }
        return true;
    }

    /**
     * 读取有界管理事实，不记录认证头和响应正文。
     *
     * @param path 固定管理路径
     * @return 管理事实 JSON
     * @throws IOException 请求失败或返回非成功状态
     */
    private com.fasterxml.jackson.databind.JsonNode managementJson(String path) throws IOException {
        var request = new Request.Builder().url(management.resolve(path).toString())
                .header("Authorization", Credentials.basic(configuration.username(), configuration.password())).get().build();
        var response = http.exchange(request);
        if (response.statusCode() != 200) throw new IOException("ALERT_TOPOLOGY_UNVERIFIED");
        return json.readTree(response.body());
    }

    /**
     * 返回本环境固定通知队列，不允许调用方提供任意目的地。
     *
     * @return 环境隔离的告警队列名
     */
    public String queue(Destination destination) { return topology(destination); }

    /** 只允许本环境已经登记的两类目的地。 */
    private String topology(Destination destination) { return prefix + destination.suffix; }

    /**
     * 编码管理 API 路径段。
     *
     * @param text 虚拟主机或拓扑名
     * @return UTF-8 百分号编码的路径段
     */
    private static String encode(String text) {
        return URLEncoder.encode(text, StandardCharsets.UTF_8).replace("+", "%20");
    }

    /** 关闭自身管理 HTTP 资源；共享消息连接由 Spring 工厂统一销毁。 */
    @PreDestroy public void close() { http.close(); }
}
