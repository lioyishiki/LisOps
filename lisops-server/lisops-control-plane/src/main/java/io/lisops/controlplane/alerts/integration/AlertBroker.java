package io.lisops.controlplane.alerts.integration;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.ConnectionFactory;
import com.rabbitmq.client.ShutdownSignalException;
import io.lisops.controlplane.alerts.repository.AlertOutboxRepository;
import io.lisops.foundation.config.RuntimeProperties;
import io.lisops.foundation.http.BoundedHttpTransport;
import io.lisops.foundation.integration.DependencyProperties;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import okhttp3.Credentials;
import okhttp3.Request;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** 原生阻塞RabbitMQ客户端；单通道单在途，以有序有界队列联合仲裁return/confirm。 */
@Component
public class AlertBroker {
    private final ConnectionFactory factory;
    private final DependencyProperties.Broker configuration;
    private final ObjectMapper json;
    private final String topology;
    private final URI management;
    private final BoundedHttpTransport http=new BoundedHttpTransport(Duration.ofSeconds(2),Duration.ofSeconds(1),262144);
    private Connection connection;
    /**
     * 绑定当前环境拓扑和外部消息身份；管理API用于检查policy中的AE。
     * @param runtime 当前环境
     * @param dependencies Broker身份
     * @param json JSON解析器
     * @param managementEndpoint 外部管理原点；空时使用Broker主机的15672端口
     * @throws IllegalArgumentException 管理端地址格式非法，或非本地回环地址未使用 HTTPS
     */
    public AlertBroker(RuntimeProperties runtime,DependencyProperties dependencies,ObjectMapper json,
            @Value("${lisops.alerts.broker-management-endpoint:}") String managementEndpoint) {
        configuration=dependencies.broker(); this.json=json; topology="lisops."+runtime.environment()+".alerts";
        String defaultScheme="local".equals(runtime.environment())?"http":"https";
        management=URI.create(managementEndpoint.isBlank()?defaultScheme+"://"+configuration.host()+":15672":managementEndpoint);
        if (management.getHost()==null || management.getUserInfo()!=null || management.getQuery()!=null || management.getFragment()!=null
                || !Set.of("http","https").contains(management.getScheme()) || management.getPort()==0 || management.getPort()>65535
                || management.getPath()!=null && !Set.of("","/").contains(management.getPath())) throw new IllegalArgumentException("Broker management origin invalid");
        if ("http".equals(management.getScheme()) && !("local".equals(runtime.environment())
                && Set.of("localhost","127.0.0.1","::1","[::1]").contains(management.getHost())))
            throw new IllegalArgumentException("Broker management requires HTTPS outside explicit local loopback");
        factory=new ConnectionFactory(); factory.setHost(configuration.host()); factory.setPort(configuration.port());
        factory.setUsername(configuration.username()); factory.setPassword(configuration.password()); factory.setVirtualHost(configuration.vhost());
        factory.setConnectionTimeout(2000); factory.setHandshakeTimeout(2000); factory.setChannelRpcTimeout(2000);
        factory.setRequestedHeartbeat(5); factory.setAutomaticRecoveryEnabled(false); factory.setTopologyRecoveryEnabled(false);
    }
    /**
     * 发布通道身份。
     * @param generation 本次真实通道代际
     * @param sequence 通道实际发布序号
     */
    public record Coordinates(UUID generation,long sequence) {}
    /**
     * 不把Broker确认解释为通知业务提交。
     * @param published 联合确认成功
     * @param returned 是否观察到return
     * @param confirmed ACK/NACK，未决为空
     * @param reason 固定仲裁原因
     */
    public record Outcome(boolean published,boolean returned,Boolean confirmed,String reason) {
        /**
         * 不允许存储层收到自相矛盾的published结果。
         * @param published 联合成功
         * @param returned 是否return
         * @param confirmed ACK状态
         * @param reason 固定仲裁原因
         * @throws IllegalArgumentException 发布成功标志与退回、确认状态或仲裁原因相互矛盾
         */
        public Outcome {
            if (published && (returned || !Boolean.TRUE.equals(confirmed) || !"ACK_ROUTED".equals(reason)))
                throw new IllegalArgumentException("Published requires an unreturned ordered ACK");
        }
    }
    /**
     * 本地顺序信号，不含消息正文或敏感凭据。
     * @param kind 原生回调产生的固定信号类型
     * @param sequence 确认信号对应的通道发布序号
     * @param multiple 确认是否覆盖该序号及此前序号
     */
    private record Signal(String kind,long sequence,boolean multiple) {}
    /**
     * 每次发送使用独立通道和attempt；listeners只入队，数据库操作留在发布线程。
     * @param pending 当前事件租约
     * @param persistCoordinates 发送前持久化通道坐标
     * @return 联合结果，任何不明状态均非成功
     * @throws org.springframework.dao.DataAccessException 发布前持久化通道坐标的回调访问数据库失败
     * @throws IllegalStateException 持久化回调发现本次发布租约已被替换或尝试已经完成
     */
    public Outcome publish(AlertOutboxRepository.Pending pending,Consumer<Coordinates> persistCoordinates) {
        persistCoordinates.accept(new Coordinates(UUID.randomUUID(),0));
        try (Channel channel=connection().createChannel()) {
            verifyTopology(); channel.confirmSelect(); long sequence=channel.getNextPublishSeqNo();
            UUID generation=UUID.randomUUID(); var signals=new ArrayBlockingQueue<Signal>(16); var polluted=new AtomicBoolean();
            listeners(channel,pending,signals,polluted); persistCoordinates.accept(new Coordinates(generation,sequence));
            var properties=new AMQP.BasicProperties.Builder().contentType("application/json").deliveryMode(2)
                    .messageId(pending.eventId().toString()).headers(Map.of("publishAttemptId",pending.attemptId().toString())).build();
            channel.basicPublish(topology,"alert",true,properties,pending.payload().getBytes(StandardCharsets.UTF_8));
            return arbitrate(channel,sequence,signals,polluted);
        } catch (IOException | TimeoutException | ShutdownSignalException failure) { return new Outcome(false,false,null,"CONNECTION_UNCERTAIN"); }
        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); return new Outcome(false,false,null,"INTERRUPTED"); }
    }
    /**
     * 安装直接原生listener，依赖锁定客户端MainLoop同步分派顺序。
     * @param channel 本次发布通道
     * @param pending 本次attempt
     * @param signals 有界顺序队列
     * @param polluted 关联/容量异常标志
     */
    private void listeners(Channel channel,AlertOutboxRepository.Pending pending,ArrayBlockingQueue<Signal> signals,AtomicBoolean polluted) {
        channel.addReturnListener(returned -> {
            var headers=returned.getProperties().getHeaders(); Object attempt=headers==null?null:headers.get("publishAttemptId");
            if (attempt==null || !pending.attemptId().toString().equals(attempt.toString())
                    || !pending.eventId().toString().equals(returned.getProperties().getMessageId())) polluted.set(true);
            offer(signals,new Signal("RETURN",0,false),polluted);
        });
        channel.addConfirmListener((tag,multiple)->offer(signals,new Signal("ACK",tag,multiple),polluted),
                (tag,multiple)->offer(signals,new Signal("NACK",tag,multiple),polluted));
        channel.addShutdownListener(cause->offer(signals,new Signal("SHUTDOWN",0,false),polluted));
    }
    /**
     * 队列满立即污染代际；回调中不执行阻塞close或数据库访问。
     * @param signals 顺序队列
     * @param signal 当前信号
     * @param polluted 当前代际标志
     */
    private static void offer(ArrayBlockingQueue<Signal> signals,Signal signal,AtomicBoolean polluted) {
        if (!signals.offer(signal)) polluted.set(true);
    }
    /**
     * ACK前所有return已依原生MainLoop顺序进入此队列；额外RPC屏障确认通道仍存活。
     * @param channel 当前通道
     * @param sequence 唯一在途序号
     * @param signals 有界顺序队列
     * @param polluted 关联污染标志
     * @return 明确联合结果
     * @throws IOException 通道屏障失败
     * @throws InterruptedException 等待被中断
     */
    private Outcome arbitrate(Channel channel,long sequence,ArrayBlockingQueue<Signal> signals,AtomicBoolean polluted) throws IOException,InterruptedException {
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(5); boolean returned=false;
        while (System.nanoTime()<deadline) {
            Signal signal=signals.poll(Math.max(1,deadline-System.nanoTime()),TimeUnit.NANOSECONDS);
            if (polluted.get()) return new Outcome(false,returned,null,"CHANNEL_POLLUTED");
            if (signal==null) break;
            if (signal.kind().equals("RETURN")) { returned=true; continue; }
            if (signal.kind().equals("SHUTDOWN")) return new Outcome(false,returned,null,"CONNECTION_UNCERTAIN");
            if (!(signal.sequence()==sequence || signal.multiple() && signal.sequence()>=sequence))
                return new Outcome(false,returned,null,"CONFIRM_ASSOCIATION_UNKNOWN");
            boolean ack=signal.kind().equals("ACK");
            if (!ack || returned) return new Outcome(false,returned,ack,returned?"UNROUTABLE":"NACK");
            channel.queueDeclarePassive(topology);
            return polluted.get() || !signals.isEmpty()?new Outcome(false,false,true,"CALLBACK_ORDER_UNCERTAIN"):new Outcome(true,false,true,"ACK_ROUTED");
        }
        return new Outcome(false,returned,null,"CONFIRM_TIMEOUT");
    }
    /**
     * 创建连接时声明持久拓扑，后续发布不自动修复被解绑的目标路由。
     * @return 当前真实连接
     * @throws IOException 连接/拓扑错误
     * @throws TimeoutException 连接超时
     */
    private synchronized Connection connection() throws IOException,TimeoutException {
        if (connection!=null && connection.isOpen()) return connection;
        connection=factory.newConnection("lisops-alerts");
        try (Channel channel=connection.createChannel()) {
            channel.exchangeDeclare(topology,"direct",true,false,Map.of());
            channel.queueDeclare(topology,true,false,false,Map.of()); channel.queueBind(topology,topology,"alert");
        }
        return connection;
    }
    /**
     * 检查实际arguments及effective policy，禁用AE掩盖mandatory不可路由。
     * @throws IOException 管理检查失败或实际拓扑不符
     */
    private void verifyTopology() throws IOException {
        String path="/api/exchanges/"+encode(configuration.vhost())+"/"+encode(topology);
        var request=new Request.Builder().url(management.resolve(path).toString()).header("Authorization",Credentials.basic(configuration.username(),configuration.password())).get().build();
        var response=http.exchange(request);
        if (response.statusCode()!=200) throw new IOException("ALERT_TOPOLOGY_UNVERIFIED");
        var actual=json.readTree(response.body());
        if (!actual.path("durable").asBoolean() || !"direct".equals(actual.path("type").asText())
                || actual.path("arguments").has("alternate-exchange") || actual.path("effective_policy_definition").has("alternate-exchange"))
            throw new IOException("ALERT_TOPOLOGY_ALTERNATE_EXCHANGE_FORBIDDEN");
    }
    /**
     * 就绪检查核验持久队列和真实绑定；发布时仍靠mandatory结果应对检查后竞态。
     * @return 持久拓扑与禁AE策略均成立时为true
     * @throws IOException 管理API或实际拓扑错误
     * @throws TimeoutException 初次连接超时
     */
    public boolean topologyAvailable() throws IOException,TimeoutException {
        connection(); verifyTopology();
        var queue=managementJson("/api/queues/"+encode(configuration.vhost())+"/"+encode(topology));
        if (!queue.path("durable").asBoolean()) return false;
        var bindings=managementJson("/api/bindings/"+encode(configuration.vhost())+"/e/"+encode(topology)+"/q/"+encode(topology));
        for (var binding:bindings) if ("alert".equals(binding.path("routing_key").asText())) return true;
        return false;
    }
    /**
     * 读取有界管理API事实，不记录认证头和响应正文。
     * @param path 固定管理路径
     * @return 管理事实JSON
     * @throws IOException 请求失败或返回非成功
     */
    private com.fasterxml.jackson.databind.JsonNode managementJson(String path) throws IOException {
        var request=new Request.Builder().url(management.resolve(path).toString()).header("Authorization",Credentials.basic(configuration.username(),configuration.password())).get().build();
        var response=http.exchange(request);
        if (response.statusCode()!=200) throw new IOException("ALERT_TOPOLOGY_UNVERIFIED");
        return json.readTree(response.body());
    }
    /**
     * 为调度消费者建立独立通道。
     * @return 真实消费通道
     * @throws IOException 消息连接错误
     * @throws TimeoutException 连接超时
     */
    public Channel consumerChannel() throws IOException,TimeoutException { return connection().createChannel(); }
    /**
     * 返回当前环境专用的站内通知队列名称。
     * @return 环境隔离的站内通知队列名
     */
    public String queue() { return topology; }
    /**
     * URL编码管理API路径段。
     * @param text 虚拟主机或拓扑名
     * @return UTF-8路径段
     */
    private static String encode(String text) { return URLEncoder.encode(text,StandardCharsets.UTF_8).replace("+","%20"); }
    /** 关闭连接与管理API连接池，停止所有回调来源。 */
    @PreDestroy public synchronized void close() { http.close(); if (connection!=null) connection.abort(2000); }
}
