package io.lisops.agentgateway.task;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.lisops.agentgateway.protocol.ProtocolFailure;
import io.lisops.agentgateway.protocol.VersionRouter;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** 使用跨语言实际协议样例验证范围、摘要与输出字节边界。 */
class TaskPayloadGuardTest {
    private final ObjectMapper json = new ObjectMapper();

    /** 六种任务样例必须同源有效，入站类型另验证九字段信封。 */
    @Test void acceptsContractFixtures() throws Exception {
        TaskPayloadGuard.dispatch(fixture("task_dispatch").path("payload"));
        for (String type : java.util.List.of("task_ack", "task_output", "task_result"))
            assertDoesNotThrow(() -> new VersionRouter().incoming(fixture(type).toString()));
    }

    /** ID、摘要、参数和整数都不能被宽松文本转换绕过。 */
    @Test void rejectsUntrustedDispatchChanges() throws Exception {
        ObjectNode frame = fixture("task_dispatch");
        ObjectNode body = (ObjectNode) frame.path("payload");
        body.put("taskId", 9007199254740993L);
        assertThrows(ProtocolFailure.class, () -> TaskPayloadGuard.dispatch(body));
        body.put("taskId", "9007199254740993"); body.putArray("args").add("-u");
        assertThrows(ProtocolFailure.class, () -> TaskPayloadGuard.dispatch(body));
        body.putArray("args"); body.put("attempt", 101);
        assertThrows(ProtocolFailure.class, () -> TaskPayloadGuard.dispatch(body));
    }

    /** 一万中文字符未超字符数，但超过十六KiB真实传输预算，必须拒绝。 */
    @Test void rejectsOutputByteOverflowAndMissingCorrelation() throws Exception {
        ObjectNode frame = fixture("task_output");
        ((ObjectNode) frame.path("payload")).put("text", "中".repeat(10000));
        assertThrows(ProtocolFailure.class, () -> new VersionRouter().incoming(frame.toString()));
        ((ObjectNode) frame.path("payload")).put("text", "safe"); frame.putNull("correlationId");
        assertThrows(ProtocolFailure.class, () -> new VersionRouter().incoming(frame.toString()));
    }

    /** STARTED必须带真实PID和开始时间，不能用空值伪造启动事实。 */
    @Test void rejectsStartedWithoutProcessEvidence() throws Exception {
        ObjectNode frame = fixture("task_ack");
        ((ObjectNode) frame.path("payload")).putNull("pid");
        assertThrows(ProtocolFailure.class, () -> new VersionRouter().incoming(frame.toString()));
    }

    /** 从仓库唯一协议源读取样例。 @param name 样例文件名 @return 样例信封 */
    private ObjectNode fixture(String name) throws Exception {
        return (ObjectNode) json.readTree(Files.readString(Path.of("../../contracts/agent/fixtures/" + name + ".json")));
    }
}
