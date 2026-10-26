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

/** 仅供基础测试的内部消息入口，验证真实发布确认及坏消息死信路径。 */
@RestController
@Profile("foundation-test")
@ConditionalOnProperty(name = "lisops.role", havingValue = "control-plane")
@RequestMapping("/internal/foundation")
public class BrokerFixtureController {
    private final EventBroker broker;

    /**
     * 绑定基础消息代理以执行测试配置下的真实发布。
     *
     * @param broker 提供发布确认、死信及消费者登记的消息组件
     */
    public BrokerFixtureController(EventBroker broker) { this.broker = broker; }

    /**
     * 发布经过契约验证的基础事件，只有发布确认后才返回已接受。
     *
     * @param event 含幂等事件标识及受限正文的基础消息
     * @return 只有发布确认完成后才返回 accepted 为 true 的统一成功响应
     * @throws Exception 真实消息发布、确认等待或 JSON 编码失败
     */
    @PostMapping("/event")
    public ApiResponse<?> event(@RequestBody EventBroker.FoundationEvent event) throws Exception {
        broker.publish(event);
        return ApiResponse.success(Map.of("accepted", true));
    }

    /**
     * 发布固定非法 JSON，供消费者死信行为验证，不能用于正式业务。
     *
     * @param event 含幂等事件标识及受限正文的基础消息
     * @return 确认固定非法 JSON 已发布后的 accepted 响应，不代表消息消费成功
     * @throws Exception 真实消息发布、确认等待或 JSON 编码失败
     */
    @PostMapping("/invalid-event")
    public ApiResponse<?> invalidEvent(@RequestBody EventBroker.FoundationEvent event) throws Exception {
        broker.publishBytes(event.eventId(), "invalid-json".getBytes(StandardCharsets.UTF_8));
        return ApiResponse.success(Map.of("accepted", true));
    }
}
