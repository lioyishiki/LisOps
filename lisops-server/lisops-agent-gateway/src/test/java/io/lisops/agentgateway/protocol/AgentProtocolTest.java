package io.lisops.agentgateway.protocol;

import static org.junit.jupiter.api.Assertions.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.Test;

/** 验证共享探针契约、严格 JSON、消息防重放、分片大小与请求关联资源边界。 */
class AgentProtocolTest {
    private final ObjectMapper json = new ObjectMapper();
    private final VersionRouter router = new VersionRouter();

    /**
     * 验证仓库中的心跳与探测响应样例能被运行时解析器正确识别。
     *
     * @throws Exception 协议夹具文件读取、JSON 解析或等待关联结果失败
     */
    @Test void checkedInAgentFixturesMatchRuntimeParser() throws Exception {
        Path fixtures = Path.of("..", "..", "contracts", "agent", "fixtures");
        assertEquals("HEARTBEAT", router.incoming(Files.readString(fixtures.resolve("heartbeat.json"))).type());
        assertEquals("PROBE_RESPONSE", router.incoming(Files.readString(fixtures.resolve("probe_response.json"))).type());
    }

    /**
     * 验证雪花实体身份精度及严格字符串类型，随机消息身份仍维持原合同。
     *
     * @throws Exception 读取协议夹具或解析 JSON 边界输入失败
     */
    @Test void entityIdsPreserveBigintDigitsAndRejectLegacyOrRoundedValues() throws Exception {
        for (String id : List.of("9007199254740993", "9223372036854775807")) {
            ObjectNode envelope = heartbeat(); envelope.put("agentId", id);
            assertEquals(id, router.incoming(envelope.toString()).agentId());
        }
        for (String id : List.of("0", "01", "+1", "1e3", "1.0", "9223372036854775808",
                "00000000-0000-0000-0000-000000000001", "1\n")) {
            ObjectNode envelope = heartbeat(); envelope.put("agentId", id);
            assertThrows(ProtocolFailure.class, () -> router.incoming(envelope.toString()), id);
        }
        ObjectNode numeric = heartbeat(); numeric.put("agentId", 9007199254740993L);
        assertThrows(ProtocolFailure.class, () -> router.incoming(numeric.toString()));
    }

    /**
     * 逐字段删除并添加额外字段，验证信封必须恰好满足九字段契约。
     *
     * @throws Exception 协议夹具文件读取、JSON 解析或等待关联结果失败
     */
    @Test void strictEnvelopeRequiresAllNineFieldsAndTypedPayloads() throws Exception {
        ObjectNode heartbeat = heartbeat();
        assertEquals("HEARTBEAT", router.incoming(heartbeat.toString()).type());
        for (String field : List.of("protocolVersion", "messageId", "agentId", "connectionEpoch", "sequence",
                "correlationId", "type", "sentAt", "payload")) {
            ObjectNode missing = heartbeat.deepCopy(); missing.remove(field);
            assertThrows(ProtocolFailure.class, () -> router.incoming(missing.toString()), field);
        }
        heartbeat.put("unexpected", "field");
        assertThrows(ProtocolFailure.class, () -> router.incoming(heartbeat.toString()));
    }

    /**
     * 验证重复键、未知版本、尾随内容、越界整数及非 UTC 表示均被拒绝。
     *
     * @throws Exception 协议夹具文件读取、JSON 解析或等待关联结果失败
     */
    @Test void malformedDuplicateUnknownVersionAndIntegerRoundingNeverDispatch() throws Exception {
        String normal = heartbeat().toString();
        assertThrows(ProtocolFailure.class, () -> router.incoming(normal.replace("\"protocolVersion\":1", "\"protocolVersion\":1,\"protocolVersion\":1")));
        for (String version : List.of("999", "4294967297", "1.0", "\"1\""))
            assertThrows(ProtocolFailure.class, () -> router.incoming(normal.replace("\"protocolVersion\":1", "\"protocolVersion\":" + version)));
        for (String epoch : List.of("0", "-1", "9007199254740992", "18446744073709551616", "1.0", "\"1\""))
            assertThrows(ProtocolFailure.class, () -> router.incoming(normal.replace("\"connectionEpoch\":1", "\"connectionEpoch\":" + epoch)));
        assertThrows(ProtocolFailure.class, () -> router.incoming(normal + " {}"));
        assertThrows(ProtocolFailure.class, () -> router.incoming(normal.replace("HEARTBEAT", "RUN_COMMAND")));
        assertThrows(ProtocolFailure.class, () -> router.incoming(normal.replace("2026-10-26T00:00:00Z", "2026-10-26T00:00:00+00:00")));
        assertEquals(9007199254740991L, router.incoming(normal.replace("\"connectionEpoch\":1", "\"connectionEpoch\":9007199254740991")).connectionEpoch());
    }

    /**
     * 验证心跳可声明未知能力，而探测仅能报告当前已启用能力。
     *
     * @throws Exception 协议夹具文件读取、JSON 解析或等待关联结果失败
     */
    @Test void heartbeatCanDeclareUnknownCapabilitiesButProbeOnlyReportsEffectiveCapabilities() throws Exception {
        ObjectNode heartbeat = heartbeat();
        ((ObjectNode) heartbeat.get("payload")).putArray("capabilities").add("PTY").add("HEARTBEAT");
        assertEquals("HEARTBEAT", router.incoming(heartbeat.toString()).type());
        heartbeat.put("type", "PROBE_RESPONSE"); heartbeat.put("correlationId", "request-1");
        ((ObjectNode) heartbeat.get("payload")).put("nonce", "probe-1");
        assertThrows(ProtocolFailure.class, () -> router.incoming(heartbeat.toString()));
        ((ObjectNode) heartbeat.get("payload")).putArray("capabilities").add("BASIC_INFO");
        assertEquals("PROBE_RESPONSE", router.incoming(heartbeat.toString()).type());
    }

    /** 验证完整帧及多字节分片累计都服从 256 KiB 字节上限。 */
    @Test void byteLimitAppliesToCompleteAndFragmentedUtf8Frames() {
        var guard = new FrameSizeGuard();
        assertEquals(262144, guard.append("a".repeat(262144), true).length());
        assertThrows(ProtocolFailure.class, () -> guard.append("a".repeat(262145), true));
        guard.clear();
        assertNull(guard.append("a".repeat(262143), false));
        assertThrows(ProtocolFailure.class, () -> guard.append("中", true));
        guard.clear();
        assertNull(guard.append("a".repeat(131072), false));
        assertEquals(262144, guard.append("a".repeat(131072), true).length());
    }

    /** 验证首序号、严格递增、重复与冲突标识，以及去重窗口淘汰边界。 */
    @Test void sequencesAndMessageIdentityAreBoundedPerConnection() {
        var sequence = new SequenceWindow();
        for (long next : new long[]{1, 2}) sequence.accept(next);
        assertThrows(ProtocolFailure.class, () -> sequence.accept(2));
        assertThrows(ProtocolFailure.class, () -> sequence.accept(1));
        sequence.accept(3); new SequenceWindow().accept(1);
        assertThrows(ProtocolFailure.class, () -> new SequenceWindow().accept(2));
        var messages = new MessageDeduplicator();
        messages.accept("message-1", "same");
        assertEquals("MESSAGE_REPLAY", assertThrows(ProtocolFailure.class, () -> messages.accept("message-1", "same")).code());
        assertEquals("MESSAGE_CONFLICT", assertThrows(ProtocolFailure.class, () -> messages.accept("message-1", "different")).code());
        for (int index = 0; index < 1025; index++) messages.accept("other-" + index, "bounded");
        messages.accept("message-1", "window expired");
    }

    /**
     * 验证乱序响应正确关联，未知关联拒绝，关闭后全部等待项失败并释放。
     *
     * @throws Exception 协议夹具文件读取、JSON 解析或等待关联结果失败
     */
    @Test void responseCorrelationSupportsReversedOrderAndCloseCleansPendingFutures() throws Exception {
        var registry = new CorrelationRegistry();
        var first = registry.request("first"); var second = registry.request("second");
        AgentEnvelope secondEnvelope = response("second"); registry.complete(secondEnvelope);
        assertSame(secondEnvelope, second.join()); assertFalse(first.isDone());
        assertThrows(ProtocolFailure.class, () -> registry.complete(response("old-epoch")));
        registry.close(); assertTrue(first.isCompletedExceptionally()); assertEquals(0, registry.size());
    }

    /**
     * 验证待响应容量上限和真实超时均能回收登记项。
     *
     * @throws Exception 协议夹具文件读取、JSON 解析或等待关联结果失败
     */
    @Test void correlationTimeoutAndCapacityAlwaysReleaseWaitingEntries() throws Exception {
        var bounded = new CorrelationRegistry();
        for (int index = 0; index < 128; index++) bounded.request("pending-" + index);
        assertEquals("REQUEST_CAPACITY", assertThrows(ProtocolFailure.class, () -> bounded.request("overflow")).code());
        bounded.close(); assertEquals(0, bounded.size());
        var timeout = new CorrelationRegistry();
        var pending = timeout.request("never-responds");
        ExecutionException failure = assertThrows(ExecutionException.class, () -> pending.get(6, TimeUnit.SECONDS));
        assertInstanceOf(TimeoutException.class, failure.getCause());
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
        while (timeout.size() != 0 && System.nanoTime() < deadline) Thread.yield();
        assertEquals(0, timeout.size());
    }

    /**
     * 在合法心跳夹具上构造指定关联标识的合法探测响应。
     *
     * @param correlation 应写入探测响应的原请求标识
     * @return 通过真实运行时解析器验证且具有指定关联标识的探测响应
     * @throws Exception 协议夹具文件读取、JSON 解析或等待关联结果失败
     */
    private AgentEnvelope response(String correlation) throws Exception {
        ObjectNode response = heartbeat(); response.put("type", "PROBE_RESPONSE"); response.put("correlationId", correlation);
        ((ObjectNode) response.get("payload")).put("nonce", "probe");
        return router.incoming(response.toString());
    }
    /**
     * 提供符合九字段契约及当前能力集合的基础心跳 JSON。
     *
     * @return 符合九字段协议的基础心跳 JSON 对象
     * @throws Exception 协议夹具文件读取、JSON 解析或等待关联结果失败
     */
    private ObjectNode heartbeat() throws Exception {
        return (ObjectNode) json.readTree("""
                {"protocolVersion":1,"messageId":"message-1","agentId":"9007199254740993","connectionEpoch":1,"sequence":1,
                 "correlationId":null,"type":"HEARTBEAT","sentAt":"2026-10-26T00:00:00Z",
                 "payload":{"platform":"windows-amd64","hostname":"host","agentVersion":"0.1.0","capabilities":["HEARTBEAT","BASIC_INFO"]}}
                """);
    }
}
