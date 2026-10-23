package io.lisops.foundation.grpc;

import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.Status;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import io.grpc.netty.shaded.io.grpc.netty.GrpcSslContexts;
import io.grpc.stub.ClientCallStreamObserver;
import io.grpc.stub.ClientResponseObserver;
import io.grpc.stub.MetadataUtils;
import io.lisops.contracts.ai.v1.DiagnoseRequest;
import io.lisops.contracts.ai.v1.DiagnosisEvent;
import io.lisops.contracts.ai.v1.DiagnosisServiceGrpc;
import io.lisops.contracts.ai.v1.HealthRequest;
import io.lisops.contracts.ai.v1.HealthResponse;
import io.lisops.contracts.ai.v1.Terminal;
import io.lisops.foundation.config.RuntimeProperties;
import io.lisops.foundation.http.RequestContext;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import jakarta.annotation.PreDestroy;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLException;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

@Component
public final class AiDiagnosticClient implements AutoCloseable {
    public enum TransportPolicy { LOCAL_LOOPBACK, TLS }
    public enum Scenario { NORMAL, TEST_DELAY }
    public record DiagnosisCall(CompletableFuture<List<DiagnosisEvent>> completion, Runnable cancel) {}
    private record ClientConfiguration(RuntimeProperties.Ai ai, String service,
                                       TransportPolicy policy, GrpcTlsProperties tls) {}

    private final ManagedChannel channel;
    private final RuntimeProperties.Ai configuration;
    private final MeterRegistry registry;
    private final String service;

    @Autowired
    public AiDiagnosticClient(RuntimeProperties properties, MeterRegistry registry, Environment environment,
                              GrpcTlsProperties tls) {
        this(new ClientConfiguration(properties.ai(), properties.role(),
                environment.acceptsProfiles(Profiles.of("local", "foundation-test"))
                        ? TransportPolicy.LOCAL_LOOPBACK : TransportPolicy.TLS, tls), registry);
    }

    public AiDiagnosticClient(RuntimeProperties.Ai configuration, MeterRegistry registry,
                              String service, TransportPolicy policy) {
        this(new ClientConfiguration(configuration, service, policy,
                new GrpcTlsProperties(null, null, null)), registry);
    }

    private AiDiagnosticClient(ClientConfiguration settings, MeterRegistry registry) {
        this.configuration = settings.ai();
        ProtocolFingerprint.sourceSha256();
        this.registry = registry;
        this.service = settings.service();
        channel = configuredChannel(settings.ai(), settings.policy(), settings.tls());
    }

    private static ManagedChannel configuredChannel(RuntimeProperties.Ai configuration, TransportPolicy policy, GrpcTlsProperties tls) {
        var target = configuration.target();
        var builder = NettyChannelBuilder.forAddress(target.getHost(), target.getPort())
                .maxInboundMessageSize(262144).disableRetry();
        if ("http".equals(target.getScheme())) {
            if (policy != TransportPolicy.LOCAL_LOOPBACK || !isLoopback(target.getHost())) {
                throw new IllegalArgumentException("lisops.ai.target: plaintext requires explicit local loopback profile");
            }
            builder.usePlaintext();
        } else {
            configureMutualTls(builder, tls);
        }
        return builder.build();
    }

    private static void configureMutualTls(NettyChannelBuilder builder, GrpcTlsProperties tls) {
        if (tls.certificateFile() == null || tls.privateKeyFile() == null || tls.trustBundleFile() == null) {
            throw new IllegalArgumentException("lisops.ai.tls: client certificate, private key and trust bundle required");
        }
        try {
            builder.sslContext(GrpcSslContexts.forClient()
                    .keyManager(tls.certificateFile().toFile(), tls.privateKeyFile().toFile())
                    .trustManager(tls.trustBundleFile().toFile()).build());
        } catch (SSLException | IllegalArgumentException exception) {
            throw new IllegalArgumentException("lisops.ai.tls: certificate configuration invalid");
        }
    }

    private static boolean isLoopback(String host) {
        try {
            return InetAddress.getByName(host).isLoopbackAddress();
        } catch (UnknownHostException exception) {
            return false;
        }
    }

    public boolean health() {
        String traceId = UUID.randomUUID().toString().replace("-", "");
        var context = new RequestContext("health-" + UUID.randomUUID(), traceId,
                "1111111111111111", "00-" + traceId + "-1111111111111111-01");
        try {
            return DiagnosisServiceGrpc.newBlockingStub(channel)
                    .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(metadata(context, Scenario.NORMAL)))
                    .withDeadlineAfter(1500, TimeUnit.MILLISECONDS)
                    .health(HealthRequest.getDefaultInstance()).getStatus() == HealthResponse.Status.SERVING;
        } catch (io.grpc.StatusRuntimeException exception) {
            return false;
        }
    }

    public List<DiagnosisEvent> diagnose(DiagnoseRequest request, RequestContext context) {
        try {
            return startDiagnosis(request, context, Scenario.NORMAL).completion().join();
        } catch (CompletionException exception) {
            if (exception.getCause() instanceof AiDiagnosticException failure) {
                throw failure;
            }
            throw exception;
        }
    }

    public DiagnosisCall startDiagnosis(DiagnoseRequest request, RequestContext context, Scenario scenario) {
        var observer = new DiagnosisObserver(request, registry, service);
        DiagnosisServiceGrpc.newStub(channel)
                .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(metadata(context, scenario)))
                .withMaxOutboundMessageSize(65536)
                .withDeadlineAfter(configuration.deadline().toMillis(), TimeUnit.MILLISECONDS)
                .diagnose(request, observer);
        return new DiagnosisCall(observer.completion, observer::cancel);
    }

    private static Metadata metadata(RequestContext context, Scenario scenario) {
        var metadata = new Metadata();
        metadata.put(Metadata.Key.of("traceparent", Metadata.ASCII_STRING_MARSHALLER), context.traceparent());
        metadata.put(Metadata.Key.of("x-request-id", Metadata.ASCII_STRING_MARSHALLER), context.requestId());
        if (scenario == Scenario.TEST_DELAY) {
            metadata.put(Metadata.Key.of("x-lisops-test-delay-ms", Metadata.ASCII_STRING_MARSHALLER), "2000");
        }
        return metadata;
    }

    @Override
    @PreDestroy
    public void close() {
        channel.shutdownNow();
    }

    private static final class DiagnosisObserver implements ClientResponseObserver<DiagnoseRequest, DiagnosisEvent> {
        private final DiagnoseRequest request;
        private final MeterRegistry registry;
        private final String service;
        private final Timer.Sample timer;
        private final List<DiagnosisEvent> events = new ArrayList<>();
        private final CompletableFuture<List<DiagnosisEvent>> completion = new CompletableFuture<>();
        private ClientCallStreamObserver<DiagnoseRequest> stream;

        private DiagnosisObserver(DiagnoseRequest request, MeterRegistry registry, String service) {
            this.request = request;
            this.registry = registry;
            this.service = service;
            timer = Timer.start(registry);
        }

        @Override
        public void beforeStart(ClientCallStreamObserver<DiagnoseRequest> stream) {
            this.stream = stream;
        }

        @Override
        public void onNext(DiagnosisEvent event) {
            if (!validEvent(event)) {
                stream.cancel("INVALID_DIAGNOSIS_STREAM", null);
                fail(Status.INTERNAL);
                return;
            }
            events.add(event);
        }

        private boolean validEvent(DiagnosisEvent event) {
            return events.size() < 64 && event.getSequence() == events.size() + 1L
                    && event.getDiagnosisId().equals(request.getDiagnosisId())
                    && event.getRunId().equals(request.getRunId())
                    && event.getTraceId().equals(request.getTraceId())
                    && event.getEmittedAtUnixMs() > 0
                    && event.getBodyCase() != DiagnosisEvent.BodyCase.BODY_NOT_SET
                    && (events.isEmpty() || !events.getLast().hasTerminal());
        }

        @Override
        public void onError(Throwable failure) {
            fail(Status.fromThrowable(failure));
        }

        private void fail(Status status) {
            if (completion.completeExceptionally(AiDiagnosticException.from(status))) {
                record(status.getCode().name());
            }
        }

        @Override
        public void onCompleted() {
            boolean succeeded = !events.isEmpty() && events.getLast().hasTerminal()
                    && events.getLast().getTerminal().getOutcome() == Terminal.Outcome.SUCCEEDED
                    && events.stream().filter(DiagnosisEvent::hasConclusion).count() == 1
                    && events.stream().filter(DiagnosisEvent::hasConclusion).allMatch(event ->
                        !event.getConclusion().getSummary().isBlank()
                        && List.of("FAULT", "SPIKE", "INSUFFICIENT_EVIDENCE").contains(event.getConclusion().getAssessment()));
            if (!succeeded) {
                fail(Status.INTERNAL);
            } else if (completion.complete(List.copyOf(events))) {
                record("SUCCESS");
            }
        }

        private void record(String outcome) {
            registry.counter("lisops.rpc.requests", "service", service, "rpc", "Diagnose", "outcome", outcome).increment();
            timer.stop(registry.timer("lisops.rpc.duration", "service", service, "rpc", "Diagnose", "outcome", outcome));
        }

        private void cancel() {
            stream.cancel("CALLER_CANCELLED", null);
        }
    }
}
