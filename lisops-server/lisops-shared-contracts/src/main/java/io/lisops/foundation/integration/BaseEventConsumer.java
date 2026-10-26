package io.lisops.foundation.integration;

import java.io.IOException;
import java.util.concurrent.TimeoutException;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** 任务服务的基础消费者调度器，定时恢复消费登记并提供真实运行状态。 */
@Component
@ConditionalOnProperty(name = "lisops.role", havingValue = "task-worker")
public class BaseEventConsumer {
    private final EventBroker broker;
    private final JdbcTemplate database;
    private volatile String status = "STARTING";

    /** 注入消息代理和业务数据库，消费者从此处统一启动和恢复。 */
    public BaseEventConsumer(EventBroker broker, JdbcTemplate database) {
        this.broker = broker;
        this.database = database;
    }

    /** 周期尝试登记消费者，并以实际通道和登记状态更新可用性。 */
    @Scheduled(fixedDelay = 2000)
    public synchronized void connectConsumer() {
        try {
            broker.consume(database);
            status = broker.consumerAvailable() ? "UP" : "BROKER_UNAVAILABLE";
        } catch (IOException | TimeoutException unavailable) {
            status = "BROKER_UNAVAILABLE";
        }
    }

    /** 主动取消当前消费者并标记重连，供受保护基础夹具验证恢复行为。 */
    public synchronized State cancel() throws IOException {
        broker.cancelConsumer();
        status = "RECONNECTING";
        return new State(status, broker.consumerAvailable());
    }

    /** 返回当前状态；此前成功但消费登记已失效时实时降为不可用。 */
    public String status() {
        return "UP".equals(status) && !broker.consumerAvailable() ? "BROKER_UNAVAILABLE" : status;
    }

    /** 生成包含状态与实际登记标记的只读快照。 */
    public State state() { return new State(status(), broker.consumerAvailable()); }
    /** 基础消费者的状态和实际注册标记，供诊断及恢复夹具读取。 */
    public record State(String status, boolean registered) {}
}
