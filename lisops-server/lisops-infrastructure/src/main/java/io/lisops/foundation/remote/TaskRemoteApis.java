package io.lisops.foundation.remote;

import com.fasterxml.jackson.databind.JsonNode;
import java.net.URI;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;

/** 使用官方 Feign 承载任务领取、结果提交与精确连接派发，不引入第二套传输实现。 */
public final class TaskRemoteApis {
    /** 禁止实例化声明式客户端容器。 */
    private TaskRemoteApis() {}

    /** 控制面的任务权威，响应对象保持与公开共享任务合同一致。 */
    @FeignClient(name = "lisops-${lisops.environment}-control-plane", contextId = "taskControl",
            configuration = RemoteFeignConfiguration.Control.class)
    public interface Control {
        /** 领取或重取同一任务尝试；重复调用不代表新的执行授权。 @param request 幂等事件与可信代际 @return 权威派发决定 */
        @PostMapping("/internal/tasks/v1/claim") JsonNode claim(@RequestBody Object request);
        /** 提交已绑定实际连接的执行事实。 @param report 可信连接与类型化载荷 @return 持久化接收及可选最终确认 */
        @PostMapping("/internal/tasks/v1/report") JsonNode report(@RequestBody Object report);
    }

    /** Worker 通过发现中心选择首跳网关，再由共享路由选择实际连接归属。 */
    @FeignClient(name = "lisops-${lisops.environment}-agent-gateway", contextId = "taskGateway",
            configuration = RemoteFeignConfiguration.Control.class)
    public interface Gateway {
        /** 请求网关写入当前探针连接。 @param dispatch 权威领取响应 @return 仅表示已写入连接的回执 */
        @PostMapping("/internal/agent/v1/tasks/dispatch") JsonNode dispatch(@RequestBody Object dispatch);
    }

    /** 二次跳转只允许当前共享路由所指定的实例，禁止重新负载均衡到其他网关。 */
    @FeignClient(name = "taskOwner", url = "https://owner.invalid", contextId = "taskOwner",
            configuration = RemoteFeignConfiguration.Control.class)
    public interface Owner {
        /** 向发现中心核实的精确实例转发。 @param endpoint 已验证的实例地址 @param dispatch 包含完整连接栅栏的请求 @return 写入连接回执 */
        @PostMapping("/internal/agent/v1/tasks/dispatch/local") JsonNode dispatch(URI endpoint, @RequestBody Object dispatch);
    }
}
