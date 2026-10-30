package io.lisops.controlplane.infrastructure.ai;

import io.grpc.ClientInterceptor;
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
import io.lisops.foundation.observability.TracePropagation;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import io.opentelemetry.instrumentation.grpc.v1_6.GrpcTelemetry;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLException;

/** 管理 AI gRPC 连接和流式诊断边界，验证事件顺序与终态并提供取消及调用指标。 */
public final class AiDiagnosticClient implements AutoCloseable {
    /** 限定 gRPC 传输策略；明文只可用于明确本地回环场景。 */
    public enum TransportPolicy { LOCAL_LOOPBACK, TLS }
    /** 区分标准调用和基础测试延迟，不将测试行为混入正常诊断请求。 */
    public enum Scenario { NORMAL, TEST_DELAY }
    /**
     * 流式诊断的完成结果及显式取消句柄，取消作用于底层 RPC。
     *
     * @param completion 诊断流结束后得到完整事件列表的异步结果
     * @param cancel 取消当前底层诊断 RPC 的动作
     */
    public record DiagnosisCall(CompletableFuture<List<DiagnosisEvent>> completion, Runnable cancel) {}
    /**
     * AI 客户端内部构造参数，聚合服务、传输策略与证书边界。
     *
     * @param ai AI 目标地址和诊断调用期限
     * @param service 记录 RPC 指标时使用的固定服务角色
     * @param policy 明文回环或双向 TLS 的明确传输策略
     * @param tls 外部提供的客户端证书、私钥及信任包配置
     */
    public record ClientConfiguration(RuntimeProperties.Ai ai, String service,
                                      TransportPolicy policy, GrpcTlsProperties tls) {}

    private final ManagedChannel channel;
    private final RuntimeProperties.Ai configuration;
    private final MeterRegistry registry;
    private final String service;
    private final TracePropagation tracing;

    /**
     * 根据运行配置和传输策略建立受限通道，启动前校验共享协议生成指纹。
     *
     * @param settings 聚合 AI 地址、服务身份、传输策略及证书的内部配置
     * @param registry 记录应用计数、耗时和连接数量的指标注册表
     * @param tracing 与 HTTP 共用的标准 SDK 和传播器
     * @throws IllegalArgumentException 明文目标违反明确回环策略，或 TLS 材料缺失、无效
     */
    public AiDiagnosticClient(ClientConfiguration settings, MeterRegistry registry, TracePropagation tracing) {
        this.configuration = settings.ai();
        ProtocolFingerprint.sourceSha256();
        this.registry = registry;
        this.service = settings.service();
        this.tracing = tracing;
        channel = configuredChannel(settings, GrpcTelemetry.create(tracing.telemetry()).newClientInterceptor());
    }

    /**
     * 按明确策略建立本地回环明文或双向 TLS 通道，限制消息大小并禁用隐式重试。
     *
     * @param settings AI 目标、明确策略和外部证书材料
     * @param interceptor 官方追踪拦截器，管理异步与取消的真实客户端跨度
     * @return 满足传输策略及入站消息上限、禁用自动重试的已建立管理通道
     * @throws IllegalArgumentException 明文地址违反明确回环策略，或 TLS 材料缺失、无效
     */
    private static ManagedChannel configuredChannel(ClientConfiguration settings, ClientInterceptor interceptor) {
        var target = settings.ai().target();
        var builder = NettyChannelBuilder.forAddress(target.getHost(), target.getPort())
                .maxInboundMessageSize(262144).disableRetry().intercept(interceptor);
        if ("http".equals(target.getScheme())) {
            if (settings.policy() != TransportPolicy.LOCAL_LOOPBACK || !isLoopback(target.getHost())) {
                throw new IllegalArgumentException("lisops.ai.target: plaintext requires explicit local loopback profile");
            }
            builder.usePlaintext();
        } else {
            configureMutualTls(builder, settings.tls());
        }
        return builder.build();
    }

    /**
     * 要求客户端证书、私钥及信任包齐备，并创建双向 TLS 上下文。
     *
     * @param builder 待配置客户端证书和信任材料的 Netty 通道构建器
     * @param tls 外部提供的客户端证书、私钥及信任包配置
     * @throws IllegalArgumentException 证书、私钥或信任包缺失及无效
     */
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

    /**
     * 解析目标地址并确认回环，解析失败时不允许明文例外。
     *
     * @param host 目标主机名或 IP 地址，显式明文例外只允许回环地址
     * @return 主机成功解析且为回环地址时为 true；解析失败为 false
     */
    private static boolean isLoopback(String host) {
        try {
            return InetAddress.getByName(host).isLoopbackAddress();
        } catch (UnknownHostException exception) {
            return false;
        }
    }

    /**
     * 以独立追踪上下文和短期限调用健康 RPC；传输异常按不可用处理。
     *
     * @return 健康 RPC 明确报告 SERVING 时为 true；其它状态或传输失败为 false
     */
    public boolean health() {
        // 健康检查是独立 RPC，由官方拦截器创建根跨度，不再手造固定 span ID。
        try (Scope ignored = Context.root().makeCurrent()) {
            return DiagnosisServiceGrpc.newBlockingStub(channel)
                    .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(metadata("health-" + UUID.randomUUID(), Scenario.NORMAL)))
                    .withDeadlineAfter(1500, TimeUnit.MILLISECONDS)
                    .health(HealthRequest.getDefaultInstance()).getStatus() == HealthResponse.Status.SERVING;
        } catch (io.grpc.StatusRuntimeException exception) {
            return false;
        }
    }

    /**
     * 等待标准诊断完成，保留已映射的业务异常语义。
     *
     * @param request 携带诊断、运行、证据和预算约束的 protobuf 请求
     * @param context 当前调用的请求和 W3C 链路上下文
     * @return 已验证顺序、身份、唯一结论和成功终态的不可变事件列表，至少包含终态
     * @throws AiDiagnosticException 诊断调用失败，或返回流不满足身份、顺序与终态契约
     * @throws CompletionException 异步调用以尚未映射为 AI 业务异常的原因失败
     */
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

    /**
     * 以消息大小、调用期限及追踪元数据启动流式诊断，返回完成及取消句柄。
     *
     * @param request 当前唯一诊断运行的 protobuf 请求，与响应身份及事件序列绑定
     * @param context 当前调用的请求和 W3C 链路上下文
     * @param scenario 标准诊断或显式合成延迟场景
     * @return 包含完整事件异步结果及底层 RPC 取消动作的调用句柄
     */
    public DiagnosisCall startDiagnosis(DiagnoseRequest request, RequestContext context, Scenario scenario) {
        var observer = new DiagnosisObserver(request, registry, service);
        try (Scope ignored = tracing.parent(context).makeCurrent()) {
            DiagnosisServiceGrpc.newStub(channel)
                    .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(metadata(context.requestId(), scenario)))
                    .withMaxOutboundMessageSize(65536)
                    .withDeadlineAfter(configuration.deadline().toMillis(), TimeUnit.MILLISECONDS)
                    .diagnose(request, observer);
        }
        return new DiagnosisCall(observer.completion, observer::cancel);
    }

    /**
     * 只传播项目请求标识和显式测试场景，W3C 头由官方拦截器唯一注入。
     *
     * @param requestId 当前调用已验证的请求标识
     * @param scenario 是否明确添加合成延迟测试头的场景
     * @return 仅含项目关联及显式测试头的元数据，不含重复 W3C 头
     */
    private static Metadata metadata(String requestId, Scenario scenario) {
        var metadata = new Metadata();
        metadata.put(Metadata.Key.of("x-request-id", Metadata.ASCII_STRING_MARSHALLER), requestId);
        if (scenario == Scenario.TEST_DELAY) {
            metadata.put(Metadata.Key.of("x-lisops-test-delay-ms", Metadata.ASCII_STRING_MARSHALLER), "2000");
        }
        return metadata;
    }

    /** 中止 gRPC 通道及未完成调用，释放传输线程资源。 */
    @Override
    public void close() {
        channel.shutdownNow();
    }

    /** 验证单次诊断流的身份、序号、数量和唯一终态，并确保完成指标仅记一次。 */
    private static final class DiagnosisObserver implements ClientResponseObserver<DiagnoseRequest, DiagnosisEvent> {
        private final DiagnoseRequest request;
        private final MeterRegistry registry;
        private final String service;
        private final Timer.Sample timer;
        private final List<DiagnosisEvent> events = new ArrayList<>();
        private final CompletableFuture<List<DiagnosisEvent>> completion = new CompletableFuture<>();
        private ClientCallStreamObserver<DiagnoseRequest> stream;

        /**
         * 绑定当前诊断身份并启动耗时计时，所有事件仅属于该次调用。
         *
         * @param request 携带诊断、运行、证据和预算约束的 protobuf 请求
         * @param registry 记录应用计数、耗时和连接数量的指标注册表
         * @param service 记录 RPC 指标时使用的固定服务角色
         */
        private DiagnosisObserver(DiagnoseRequest request, MeterRegistry registry, String service) {
            this.request = request;
            this.registry = registry;
            this.service = service;
            timer = Timer.start(registry);
        }

        /**
         * 保存底层可取消流句柄，供输入异常或调用方取消时终止 RPC。
         *
         * @param stream 当前诊断 RPC 的可取消底层流句柄
         */
        @Override
        public void beforeStart(ClientCallStreamObserver<DiagnoseRequest> stream) {
            this.stream = stream;
        }

        /**
         * 验证事件后累计；非法流立即取消并以固定传输失败结束。
         *
         * @param event 当前诊断流收到的单个 protobuf 事件
         */
        @Override
        public void onNext(DiagnosisEvent event) {
            if (!validEvent(event)) {
                stream.cancel("INVALID_DIAGNOSIS_STREAM", null);
                fail(Status.INTERNAL);
                return;
            }
            events.add(event);
        }

        /**
         * 限制事件数量和连续序号，要求诊断、运行、链路身份一致且终态后不能追加事件。
         *
         * @param event 当前诊断流收到的单个 protobuf 事件
         * @return 事件未超过数量限制且身份、时间、连续序号及终态位置合法时为 true
         */
        private boolean validEvent(DiagnosisEvent event) {
            return events.size() < 64 && event.getSequence() == events.size() + 1L
                    && event.getDiagnosisId().equals(request.getDiagnosisId())
                    && event.getRunId().equals(request.getRunId())
                    && event.getTraceId().equals(request.getTraceId())
                    && event.getEmittedAtUnixMs() > 0
                    && event.getBodyCase() != DiagnosisEvent.BodyCase.BODY_NOT_SET
                    && (events.isEmpty() || !events.getLast().hasTerminal());
        }

        /**
         * 将 RPC 异常提取为传输状态，交给统一失败路径。
         *
         * @param failure 底层传输或异步回调报告的失败，不直接公开其正文
         */
        @Override
        public void onError(Throwable failure) {
            fail(Status.fromThrowable(failure));
        }

        /**
         * 仅在首次完成失败时记录指标，重复回调不会重复计数。
         *
         * @param status 需要转换为固定业务错误的 gRPC 传输状态
         */
        private void fail(Status status) {
            if (completion.completeExceptionally(AiDiagnosticException.from(status))) {
                record(status.getCode().name());
            }
        }

        /** 要求成功终态及唯一合法结论，缺少终态或结论时不能报告成功。 */
        @Override
        public void onCompleted() {
            // RPC 正常结束不等于业务成功，必须同时存在唯一合法结论和成功终态。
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

        /**
         * 按固定服务、RPC 和结果维度累计数量及耗时。
         *
         * @param outcome 固定的调用结果类别，不包含异常正文或用户输入
         */
        private void record(String outcome) {
            registry.counter("lisops.rpc.requests", "service", service, "rpc", "Diagnose", "outcome", outcome).increment();
            timer.stop(registry.timer("lisops.rpc.duration", "service", service, "rpc", "Diagnose", "outcome", outcome));
        }

        /** 把调用方取消传给底层 RPC，让远端及时释放诊断资源。 */
        private void cancel() {
            stream.cancel("CALLER_CANCELLED", null);
        }
    }
}
