package io.lisops.agentgateway.protocol;

import static org.junit.jupiter.api.Assertions.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.lisops.agentgateway.evidence.EvidenceRequestGuard;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;

/** 验证新增观测不能扩展标签、借用关联或携带任意诊断执行参数。 */
class TelemetryProtocolTest {
    private final ObjectMapper json = new ObjectMapper();

    /**
     * 有效观测可入站，标签冒充、缺少单位语义或非有限观测被拒绝。
     * @throws Exception 读取或解析测试合同失败
     */
    @Test void metricBatchRejectsSelfAssertedLabelsAndInvalidAvailability() throws Exception {
        ObjectNode batch = fixture("metrics_batch.json");
        assertEquals("METRICS_BATCH", new VersionRouter().incoming(batch.toString()).type());
        ObjectNode sample = (ObjectNode) batch.path("payload").path("samples").get(0);
        sample.putObject("dimensions").put("host_id", "other-host");
        assertThrows(ProtocolFailure.class, () -> new VersionRouter().incoming(batch.toString()));
        sample.putObject("dimensions"); sample.put("availability", "UNAVAILABLE");
        assertThrows(ProtocolFailure.class, () -> MetricPayloadGuard.batch(batch.path("payload")));
        sample.putNull("value"); sample.put("reason", "UNSUPPORTED");
        assertDoesNotThrow(() -> MetricPayloadGuard.batch(batch.path("payload")));
    }

    /**
     * 保留混批中的合法点，目录归属和数值域错误交给控制面逐点返回拒绝。
     * @throws Exception 读取或解析测试合同失败
     */
    @Test void metricBusinessErrorsReachThePerPointAdjudicator() throws Exception {
        ObjectNode batch = fixture("metrics_batch.json");
        var samples = (com.fasterxml.jackson.databind.node.ArrayNode) batch.path("payload").path("samples");
        ObjectNode unknown = ((ObjectNode) samples.get(0)).deepCopy();
        unknown.put("sampleId", "00000000-0000-4000-8000-000000000021");
        unknown.put("metric", "lisops_host_unknown_v1");
        ObjectNode wrongDimension = ((ObjectNode) samples.get(0)).deepCopy();
        wrongDimension.put("sampleId", "00000000-0000-4000-8000-000000000022");
        wrongDimension.putObject("dimensions").put("device", "aggregate");
        wrongDimension.put("value", 101);
        samples.add(unknown); samples.add(wrongDimension);
        assertEquals("METRICS_BATCH", new VersionRouter().incoming(batch.toString()).type());
    }

    /**
     * 响应关联同时约束消息类型，错误业务不能完成待诊断请求。
     * @throws Exception 读取或解析测试合同失败
     */
    @Test void correlationRequiresTheRegisteredResponseType() throws Exception {
        var registry = new CorrelationRegistry();
        var result = registry.request("diagnostic", "EVIDENCE_RESPONSE", Duration.ofSeconds(1));
        try {
            var wrong = new AgentEnvelope(1, "response", "agent", 1, 1, "diagnostic", "PROBE_RESPONSE", Instant.now().toString(), json.createObjectNode());
            assertThrows(ProtocolFailure.class, () -> registry.complete(wrong));
            assertFalse(result.isDone());
            var correct = new AgentEnvelope(1, "response", "agent", 1, 2, "diagnostic", "EVIDENCE_RESPONSE", Instant.now().toString(), json.createObjectNode());
            registry.complete(correct); assertSame(correct, result.join());
        } finally { registry.close(); }
    }

    /**
     * 类型化诊断拒绝多余命令和失效期限，合法请求使用受控参数。
     * @throws Exception 读取或解析测试合同失败
     */
    @Test void evidenceRequestRejectsCommandsAndExpiredDeadlines() throws Exception {
        ObjectNode request = (ObjectNode) fixture("evidence_request.json").path("payload");
        request.put("deadline", Instant.now().plusSeconds(9).toString());
        assertDoesNotThrow(() -> EvidenceRequestGuard.validate(request));
        ((ObjectNode) request.path("parameters")).put("shell", "extra");
        assertThrows(ProtocolFailure.class, () -> EvidenceRequestGuard.validate(request));
        ((ObjectNode) request.path("parameters")).remove("shell");
        request.put("deadline", Instant.now().minusMillis(1).toString());
        assertThrows(ProtocolFailure.class, () -> EvidenceRequestGuard.validate(request));
    }

    /**
     * 读取正式维护的合成合同样例，未将其当成真实主机来源。
     * @param name 样例文件名
     * @return 已解析样例
     * @throws Exception 文件读取或解析失败
     */
    private ObjectNode fixture(String name) throws Exception {
        return (ObjectNode) json.readTree(Files.readString(Path.of("..", "..", "contracts", "agent", "fixtures", name)));
    }
}
