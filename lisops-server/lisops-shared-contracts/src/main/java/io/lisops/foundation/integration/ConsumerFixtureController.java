package io.lisops.foundation.integration;

import io.lisops.foundation.http.ApiResponse;
import java.io.IOException;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Profile("foundation-test")
@ConditionalOnProperty(name = "lisops.role", havingValue = "task-worker")
@RequestMapping("/internal/foundation/consumer")
public class ConsumerFixtureController {
    private final BaseEventConsumer consumer;

    public ConsumerFixtureController(BaseEventConsumer consumer) { this.consumer = consumer; }

    @GetMapping("/status")
    public ApiResponse<BaseEventConsumer.State> status() { return ApiResponse.success(consumer.state()); }

    @PostMapping("/cancel")
    public ApiResponse<BaseEventConsumer.State> cancel() throws IOException { return ApiResponse.success(consumer.cancel()); }
}
