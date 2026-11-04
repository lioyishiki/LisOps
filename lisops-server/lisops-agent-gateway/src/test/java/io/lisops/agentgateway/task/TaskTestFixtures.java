package io.lisops.agentgateway.task;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.lisops.agentgateway.connection.AgentRoute;
import io.lisops.agentgateway.protocol.AgentEnvelope;
import io.lisops.agentgateway.protocol.VersionRouter;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

/** 让传输行为测试复用仓库协议样例，避免另造一份任务载荷合同。 */
final class TaskTestFixtures {
    static final ObjectMapper JSON = new ObjectMapper();
    static final String AGENT_ID = "9007199254740995";
    static final String HOST_ID = "9007199254740994";
    static final String GENERATION = "g".repeat(43);
    static final String CREDENTIAL = "test-credential";

    /** 禁止实例化只提供协议样例的测试夹具。 */
    private TaskTestFixtures() {}

    /**
     * 从唯一协议源取得独立可修改的样例。
     * @param name 不含扩展名的任务样例名
     * @return 样例九字段信封
     * @throws IOException 样例不存在或 JSON 无法读取
     */
    static ObjectNode frame(String name) throws IOException {
        return (ObjectNode) JSON.readTree(Files.readString(Path.of("../../contracts/agent/fixtures/" + name + ".json")));
    }

    /**
     * 使用真实入站解析器建立已经过协议验证的报告。
     * @param name 入站任务样例名
     * @return 已验证的任务信封
     * @throws IOException 样例读取失败
     */
    static AgentEnvelope incoming(String name) throws IOException {
        return new VersionRouter().incoming(frame(name).toString());
    }

    /**
     * 建立与协议样例身份一致的精确连接栅栏。
     * @param gatewayId 持有连接的网关实例
     * @return 尚未过期的指定网关路由
     */
    static AgentRoute route(String gatewayId) {
        return new AgentRoute(AGENT_ID, gatewayId, "original-connection", "1",
                Instant.now().plusSeconds(30).toString(), GENERATION);
    }

    /**
     * 模拟控制面已完成审批和持久占位后的领取结果。
     * @return 与真实派发样例一致的权威领取对象
     * @throws IOException 派发样例读取失败
     */
    static ObjectNode claim() throws IOException {
        var claim = JSON.createObjectNode().put("accepted", true).put("cancel", false)
                .put("agentId", AGENT_ID).put("connectionEpoch", 1).put("reason", "READY");
        claim.set("dispatch", frame("task_dispatch").path("payload"));
        return claim;
    }

    /**
     * 从原始报告提取控制面允许探针回收账本的唯一四字段确认。
     * @param report 已校验的最终结果报告
     * @return 明确持久接收并绑定原报告的回执
     */
    static ObjectNode receipt(AgentEnvelope report) {
        var ack = JSON.createObjectNode();
        for (String field : List.of("taskId", "attempt", "commandHash", "outputHash"))
            ack.set(field, report.payload().path(field));
        var receipt = JSON.createObjectNode().put("accepted", true).put("reason", "PERSISTED");
        receipt.set("resultAck", ack);
        return receipt;
    }
}
