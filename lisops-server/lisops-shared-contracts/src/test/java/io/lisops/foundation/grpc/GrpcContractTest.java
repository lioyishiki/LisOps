package io.lisops.foundation.grpc;

import com.google.protobuf.CodedOutputStream;
import io.grpc.Status;
import io.lisops.contracts.ai.v1.DiagnoseRequest;
import io.lisops.contracts.ai.v1.Diagnosis;
import io.lisops.foundation.config.RuntimeProperties;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class GrpcContractTest {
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

    @Test
    void statusesHaveStableBusinessCodes() {
        assertEquals("AI_TIMEOUT", AiDiagnosticException.from(Status.DEADLINE_EXCEEDED).code());
        assertEquals("AI_INVALID_ARGUMENT", AiDiagnosticException.from(Status.INVALID_ARGUMENT).code());
        assertEquals("AI_UNAVAILABLE", AiDiagnosticException.from(Status.UNAVAILABLE).code());
        assertEquals("AI_CANCELLED", AiDiagnosticException.from(Status.CANCELLED).code());
        assertEquals("AI_FAILURE", AiDiagnosticException.from(Status.INTERNAL.withDescription("secret")).code());
        assertFalse(AiDiagnosticException.from(Status.INTERNAL.withDescription("secret")).getMessage().contains("secret"));
    }

    @Test
    void plaintextRequiresExplicitLocalProfileAndLoopback() {
        var remote = new RuntimeProperties.Ai(URI.create("http://192.0.2.10:50051"), Duration.ofMillis(500));
        var local = new RuntimeProperties.Ai(URI.create("http://127.0.0.1:50051"), Duration.ofMillis(500));
        var registry = new SimpleMeterRegistry();
        try {
            assertThrows(IllegalArgumentException.class, () -> new AiDiagnosticClient(remote, registry,
                    "control-plane", AiDiagnosticClient.TransportPolicy.LOCAL_LOOPBACK));
            assertThrows(IllegalArgumentException.class, () -> new AiDiagnosticClient(local, registry,
                    "control-plane", AiDiagnosticClient.TransportPolicy.TLS));
        } finally {
            registry.close();
        }
    }
}
