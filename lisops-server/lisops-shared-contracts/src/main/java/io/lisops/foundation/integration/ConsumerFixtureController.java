package io.lisops.foundation.integration;

import io.lisops.foundation.http.ApiResponse;
import java.io.IOException;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 仅在任务服务基础测试配置启用的消费者状态和取消入口。 */
@RestController
@Profile("foundation-test")
@ConditionalOnProperty(name = "lisops.role", havingValue = "task-worker")
@RequestMapping("/internal/foundation/consumer")
public class ConsumerFixtureController {
    private final BaseEventConsumer consumer;

    /**
     * 绑定由调度器维护的基础消费者。
     *
     * @param consumer 由任务服务调度维护的基础消息消费者
     */
    public ConsumerFixtureController(BaseEventConsumer consumer) { this.consumer = consumer; }

    /**
     * 返回消费者实际状态和登记快照。
     *
     * @return 包含消费者真实状态及登记标记的统一成功响应
     */
    @GetMapping("/status")
    public ApiResponse<BaseEventConsumer.State> status() { return ApiResponse.success(consumer.state()); }

    /**
     * 主动取消消费者并返回重连状态，用于验证调度恢复。
     *
     * @return 包含取消后 RECONNECTING 状态及实际登记标记的成功响应
     * @throws IOException 网络、请求正文或受控资源读取失败
     */
    @PostMapping("/cancel")
    public ApiResponse<BaseEventConsumer.State> cancel() throws IOException { return ApiResponse.success(consumer.cancel()); }
}
