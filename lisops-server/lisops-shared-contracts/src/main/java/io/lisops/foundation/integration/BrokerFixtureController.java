package io.lisops.foundation.integration;

import io.lisops.foundation.http.ApiResponse;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Profile("foundation-test")
@ConditionalOnProperty(name = "lisops.role", havingValue = "control-plane")
@RequestMapping("/internal/foundation")
public class BrokerFixtureController {
    private final EventBroker broker;

    public BrokerFixtureController(EventBroker broker) { this.broker = broker; }

    @PostMapping("/event")
    public ApiResponse<?> event(@RequestBody EventBroker.FoundationEvent event) throws Exception {
        broker.publish(event);
        return ApiResponse.success(Map.of("accepted", true));
    }

    @PostMapping("/invalid-event")
    public ApiResponse<?> invalidEvent(@RequestBody EventBroker.FoundationEvent event) throws Exception {
        broker.publishBytes(event.eventId(), "invalid-json".getBytes(StandardCharsets.UTF_8));
        return ApiResponse.success(Map.of("accepted", true));
    }
}
