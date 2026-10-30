package io.lisops.controlplane.infrastructure.ai;

import com.google.protobuf.CodedOutputStream;
import io.grpc.Status;
import io.lisops.contracts.ai.v1.DiagnoseRequest;
import io.lisops.contracts.ai.v1.Diagnosis;
import io.lisops.foundation.config.RuntimeProperties;
import io.lisops.foundation.observability.TracePropagation;
import io.lisops.foundation.observability.TracingTestSupport;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** 验证 protobuf 前向兼容、稳定错误映射及明文传输的显式回环边界。 */
class GrpcContractTest {
    /**
     * 验证新增可选字段可保留并兼容解析，协议描述和生成指纹保持正确。
     *
     * @throws Exception protobuf 测试字节流编码失败
     */
    @Test
    void optionalUnknownFieldRemainsWireCompatible() throws Exception {
        var bytes = new ByteArrayOutputStream();
        var output = CodedOutputStream.newInstance(bytes);
        output.writeString(3, "synthetic-host");
        output.writeString(100, "future-optional-field");
        output.flush();
        assertEquals("synthetic-host", DiagnoseRequest.parseFrom(bytes.toByteArray()).getHostId());
        assertTrue(DiagnoseRequest.parseFrom(bytes.toByteArray()).getUnknownFields().hasField(100));
        assertEquals("lisops/ai/v1/diagnosis.proto", Diagnosis.getDescriptor().getName());
        assertEquals("lisops.ai.v1", Diagnosis.getDescriptor().getPackage());
        assertTrue(ProtocolFingerprint.sourceSha256().matches("[0-9a-f]{64}"));
    }

    /** 验证常见 gRPC 状态映射稳定业务码且远端描述不会泄露。 */
    @Test
    void statusesHaveStableBusinessCodes() {
        assertEquals("AI_TIMEOUT", AiDiagnosticException.from(Status.DEADLINE_EXCEEDED).code());
        assertEquals("AI_INVALID_ARGUMENT", AiDiagnosticException.from(Status.INVALID_ARGUMENT).code());
        assertEquals("AI_UNAVAILABLE", AiDiagnosticException.from(Status.UNAVAILABLE).code());
        assertEquals("AI_CANCELLED", AiDiagnosticException.from(Status.CANCELLED).code());
        assertEquals("AI_FAILURE", AiDiagnosticException.from(Status.INTERNAL.withDescription("secret")).code());
        assertFalse(AiDiagnosticException.from(Status.INTERNAL.withDescription("secret")).getMessage().contains("secret"));
    }

    /** 验证远程明文和非本地策略下的明文通道均拒绝建立。 */
    @Test
    void plaintextRequiresExplicitLocalProfileAndLoopback() {
        var remote = new RuntimeProperties.Ai(URI.create("http://192.0.2.10:50051"), Duration.ofMillis(500));
        var local = new RuntimeProperties.Ai(URI.create("http://127.0.0.1:50051"), Duration.ofMillis(500));
        var registry = new SimpleMeterRegistry();
        try (var telemetry = TracingTestSupport.sdk()) {
            var tracing = new TracePropagation(telemetry);
            assertThrows(IllegalArgumentException.class, () -> new AiDiagnosticClient(new AiDiagnosticClient.ClientConfiguration(remote,
                    "control-plane", AiDiagnosticClient.TransportPolicy.LOCAL_LOOPBACK, new GrpcTlsProperties(null, null, null)), registry, tracing));
            assertThrows(IllegalArgumentException.class, () -> new AiDiagnosticClient(new AiDiagnosticClient.ClientConfiguration(local,
                    "control-plane", AiDiagnosticClient.TransportPolicy.TLS, new GrpcTlsProperties(null, null, null)), registry, tracing));
        } finally {
            registry.close();
        }
    }
}
