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

class AgentProtocolTest {
    private final ObjectMapper json = new ObjectMapper();
    private final VersionRouter router = new VersionRouter();

    @Test void checkedInAgentFixturesMatchRuntimeParser() throws Exception {
        Path fixtures = Path.of("..", "..", "contracts", "agent", "fixtures");
        assertEquals("HEARTBEAT", router.incoming(Files.readString(fixtures.resolve("heartbeat.json"))).type());
        assertEquals("PROBE_RESPONSE", router.incoming(Files.readString(fixtures.resolve("probe_response.json"))).type());
    }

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

    @Test void responseCorrelationSupportsReversedOrderAndCloseCleansPendingFutures() throws Exception {
        var registry = new CorrelationRegistry();
        var first = registry.request("first"); var second = registry.request("second");
        AgentEnvelope secondEnvelope = response("second"); registry.complete(secondEnvelope);
        assertSame(secondEnvelope, second.join()); assertFalse(first.isDone());
        assertThrows(ProtocolFailure.class, () -> registry.complete(response("old-epoch")));
        registry.close(); assertTrue(first.isCompletedExceptionally()); assertEquals(0, registry.size());
    }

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

    private AgentEnvelope response(String correlation) throws Exception {
        ObjectNode response = heartbeat(); response.put("type", "PROBE_RESPONSE"); response.put("correlationId", correlation);
        ((ObjectNode) response.get("payload")).put("nonce", "probe");
        return router.incoming(response.toString());
    }
    private ObjectNode heartbeat() throws Exception {
        return (ObjectNode) json.readTree("""
                {"protocolVersion":1,"messageId":"message-1","agentId":"agent-1","connectionEpoch":1,"sequence":1,
                 "correlationId":null,"type":"HEARTBEAT","sentAt":"2026-10-26T00:00:00Z",
                 "payload":{"platform":"windows-amd64","hostname":"host","agentVersion":"0.1.0","capabilities":["HEARTBEAT","BASIC_INFO"]}}
                """);
    }
}
