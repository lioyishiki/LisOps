package io.lisops.foundation.integration;

import java.io.IOException;
import java.util.concurrent.TimeoutException;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "lisops.role", havingValue = "task-worker")
public class BaseEventConsumer {
    private final EventBroker broker;
    private final JdbcTemplate database;
    private volatile String status = "STARTING";

    public BaseEventConsumer(EventBroker broker, JdbcTemplate database) {
        this.broker = broker;
        this.database = database;
    }

    @Scheduled(fixedDelay = 2000)
    public synchronized void connectConsumer() {
        try {
            broker.consume(database);
            status = broker.consumerAvailable() ? "UP" : "BROKER_UNAVAILABLE";
        } catch (IOException | TimeoutException unavailable) {
            status = "BROKER_UNAVAILABLE";
        }
    }

    public synchronized State cancel() throws IOException {
        broker.cancelConsumer();
        status = "RECONNECTING";
        return new State(status, broker.consumerAvailable());
    }

    public String status() {
        return "UP".equals(status) && !broker.consumerAvailable() ? "BROKER_UNAVAILABLE" : status;
    }

    public State state() { return new State(status(), broker.consumerAvailable()); }
    public record State(String status, boolean registered) {}
}
