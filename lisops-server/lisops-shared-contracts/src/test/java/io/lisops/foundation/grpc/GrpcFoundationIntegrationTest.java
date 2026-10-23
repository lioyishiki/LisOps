package io.lisops.foundation.grpc;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.lisops.contracts.ai.v1.Terminal;
import io.lisops.foundation.config.RuntimeProperties;
import io.lisops.foundation.http.RequestContext;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.net.URI;
import java.net.ServerSocket;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class GrpcFoundationIntegrationTest {
    private static final String TRACE_ID = "1234567890abcdef1234567890abcdef";
    private static final RequestContext CONTEXT = new RequestContext("synthetic-java-request", TRACE_ID,
            "fedcba0987654321", "00-" + TRACE_ID + "-fedcba0987654321-01");

    @Test
    void realPythonTransportDeadlineCancellationAndRecovery() throws Exception {
        URI target = URI.create(requiredEnvironment("LISOPS_TEST_AI_TARGET"));
        URI runtime = URI.create(requiredEnvironment("LISOPS_TEST_AI_RUNTIME"));
        var configuration = new RuntimeProperties.Ai(target, Duration.ofMillis(500));
        var registry = new SimpleMeterRegistry();
        try (var client = new AiDiagnosticClient(configuration,
                registry, "control-plane", AiDiagnosticClient.TransportPolicy.LOCAL_LOOPBACK)) {
            assertTrue(client.health());
            assertSuccessful(client);
            assertInvalidArgument(client);
            assertDeadline(client);
            awaitNoActiveRequests(runtime);
            var pending = client.startDiagnosis(SyntheticDiagnosticController.syntheticRequest("CPU", TRACE_ID),
                    CONTEXT, AiDiagnosticClient.Scenario.TEST_DELAY);
            awaitActiveRequests(runtime, 1);
            long cancelledAt = System.nanoTime();
            pending.cancel().run();
            var cancelled = assertThrows(CompletionException.class, () -> pending.completion().join());
            assertEquals("AI_CANCELLED", ((AiDiagnosticException) cancelled.getCause()).code());
            awaitNoActiveRequests(runtime);
            assertTrue(System.nanoTime() - cancelledAt < TimeUnit.SECONDS.toNanos(1));
            for (int attempt = 0; attempt < 10; attempt++) {
                assertSuccessful(client);
            }
            awaitNoActiveRequests(runtime);
            assertEquals(11.0, registry.get("lisops.rpc.requests").tag("outcome", "SUCCESS").counter().count());
        } finally {
            registry.close();
        }
        assertUnreachableAddress();
        System.out.println("{\"grpcJavaPython\":\"PASS\",\"deadlineMs\":500,\"recoveryCalls\":10,\"activeRequests\":0}");
    }

    private static String requiredEnvironment(String name) {
        String configured = System.getenv(name);
        if (configured == null || configured.isBlank()) {
            throw new IllegalStateException(name + " is required; integration checks cannot be skipped");
        }
        return configured;
    }

    private static void assertSuccessful(AiDiagnosticClient client) {
        var request = SyntheticDiagnosticController.syntheticRequest("CPU", TRACE_ID);
        var events = client.diagnose(request, CONTEXT);
        assertEquals(4, events.size());
        assertTrue(events.stream().allMatch(event -> event.getTraceId().equals(TRACE_ID)));
        assertTrue(events.stream().allMatch(event -> event.getDiagnosisId().equals(request.getDiagnosisId())));
        assertEquals(Terminal.Outcome.SUCCEEDED, events.getLast().getTerminal().getOutcome());
        assertEquals("SYNTHETIC_ONLY", events.getLast().getTerminal().getReasonCode());
    }

    private static void assertInvalidArgument(AiDiagnosticClient client) {
        var request = SyntheticDiagnosticController.syntheticRequest("CPU", TRACE_ID).toBuilder().setCaseType("INVALID").build();
        var failure = assertThrows(AiDiagnosticException.class, () -> client.diagnose(request, CONTEXT));
        assertEquals("AI_INVALID_ARGUMENT", failure.code());
    }

    private static void assertDeadline(AiDiagnosticClient client) {
        long startedAt = System.nanoTime();
        var pending = client.startDiagnosis(SyntheticDiagnosticController.syntheticRequest("CPU", TRACE_ID),
                CONTEXT, AiDiagnosticClient.Scenario.TEST_DELAY);
        var failure = assertThrows(CompletionException.class, () -> pending.completion().join());
        assertEquals("AI_TIMEOUT", ((AiDiagnosticException) failure.getCause()).code());
        assertTrue(System.nanoTime() - startedAt < TimeUnit.SECONDS.toNanos(1));
    }

    private static void assertUnreachableAddress() throws Exception {
        int unusedPort;
        try (var socket = new ServerSocket(0)) {
            unusedPort = socket.getLocalPort();
        }
        var configuration = new RuntimeProperties.Ai(URI.create("http://127.0.0.1:" + unusedPort), Duration.ofMillis(500));
        var registry = new SimpleMeterRegistry();
        try (var client = new AiDiagnosticClient(configuration,
                registry, "control-plane", AiDiagnosticClient.TransportPolicy.LOCAL_LOOPBACK)) {
            long startedAt = System.nanoTime();
            var failure = assertThrows(AiDiagnosticException.class, () -> client.diagnose(
                    SyntheticDiagnosticController.syntheticRequest("CPU", TRACE_ID), CONTEXT));
            assertEquals("AI_UNAVAILABLE", failure.code());
            assertTrue(System.nanoTime() - startedAt < TimeUnit.SECONDS.toNanos(1));
        } finally {
            registry.close();
        }
    }

    private static void awaitNoActiveRequests(URI runtime) throws Exception {
        awaitActiveRequests(runtime, 0);
    }

    private static void awaitActiveRequests(URI runtime, int expected) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
        try (var http = HttpClient.newBuilder().connectTimeout(Duration.ofMillis(500)).build()) {
            do {
                var request = HttpRequest.newBuilder(runtime.resolve("/__test/active")).timeout(Duration.ofMillis(500)).GET().build();
                var response = http.send(request, HttpResponse.BodyHandlers.ofString());
                assertEquals(200, response.statusCode());
                if (new ObjectMapper().readTree(response.body()).get("active").asInt() == expected) {
                    return;
                }
                Thread.sleep(5);
            } while (System.nanoTime() < deadline);
        }
        fail("Active gRPC requests did not reach expected count within one second");
    }
}
