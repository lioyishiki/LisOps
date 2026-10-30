package io.lisops.apigateway.runtime;

import io.lisops.foundation.config.RuntimeProperties;
import io.lisops.foundation.health.ReadinessState;
import io.lisops.foundation.http.ApiResponse;
import io.lisops.foundation.http.RequestContext;
import java.io.IOException;
import java.util.Map;
import java.util.function.Supplier;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/** 提供响应式网关的运行入口，外部依赖查询及资源读取不占用 Netty 事件线程。 */
@RestController
public final class GatewayRuntimeController {
    private final RuntimeProperties properties;
    private final ReadinessState readiness;
    private final Supplier<String> registryFailureCode;
    private final byte[] foundationOpenapi;
    private final byte[] identityHostsOpenapi;

    /**
     * 启动时绑定依赖快照并加载公开契约，避免请求线程进行文件读取。
     *
     * @param properties 当前运行身份
     * @param readiness 已由后台线程更新的依赖状态快照
     * @param registryFailureCode 官方发现适配器的有界诊断查询
     * @throws IOException 打包的公开 API 契约不可读取
     */
    public GatewayRuntimeController(RuntimeProperties properties, ReadinessState readiness,
                                    @Qualifier("registryFailureCode") ObjectProvider<Supplier<String>> registryFailureCode) throws IOException {
        this.properties = properties;
        this.readiness = readiness;
        this.registryFailureCode = registryFailureCode.getIfAvailable(() -> () -> "GRPC_UNAVAILABLE");
        // 契约只在启动时读取，HTTP 入口仅返回已加载字节。
        foundationOpenapi = new ClassPathResource("openapi/foundation-v1.openapi.json").getContentAsByteArray();
        identityHostsOpenapi = new ClassPathResource("openapi/identity-hosts-v1.openapi.json").getContentAsByteArray();
    }

    /**
     * 返回进程存活状态，不执行外部依赖操作。
     *
     * @param exchange 当前请求
     * @return 仅表示进程可以处理请求、不访问外部依赖的存活结果
     */
    @GetMapping("/livez")
    public ApiResponse<?> live(ServerWebExchange exchange) {
        return ReactiveRequestContext.success(exchange, Map.of("status", "UP"));
    }

    /**
     * 根据后台探测快照区分未就绪、降级与就绪响应。
     *
     * @param exchange 当前请求
     * @return 关键依赖未就绪时为 503，其余返回已有快照状态
     */
    @GetMapping("/readyz")
    public ResponseEntity<ApiResponse<?>> ready(ServerWebExchange exchange) {
        String status = readiness.status();
        if (!status.equals("DOWN")) return ResponseEntity.ok(ReactiveRequestContext.success(exchange, Map.of("status", status)));
        RequestContext context = ReactiveRequestContext.current(exchange);
        ApiResponse<?> unavailable = new ApiResponse<>("DEPENDENCY_UNAVAILABLE", "依赖尚未就绪",
                Map.of("status", "DOWN"), context.requestId(), context.traceId());
        return ResponseEntity.status(503).body(unavailable);
    }

    /**
     * 将可能阻塞的服务发现诊断查询调度到有界后台线程。
     *
     * @param exchange 已经过内部诊断身份边界的请求
     * @return 后台有界线程查询得到的依赖快照及固定服务发现错误码
     */
    @GetMapping("/internal/diagnostics")
    public Mono<ApiResponse<?>> diagnostics(ServerWebExchange exchange) {
        return Mono.<ApiResponse<?>>fromCallable(() -> ReactiveRequestContext.success(exchange,
                Map.of("dependencies", readiness.diagnosticStates(), "registryCode", registryFailureCode.get())))
                .subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * 公开当前实例角色及版本，不返回运行配置或凭据。
     *
     * @param exchange 当前请求
     * @return 不含任何运行秘密的公开角色、实例和版本
     */
    @GetMapping("/api/v1/identity")
    public ApiResponse<?> identity(ServerWebExchange exchange) {
        return ReactiveRequestContext.success(exchange,
                Map.of("role", properties.role(), "instanceId", properties.instanceId(), "version", "0.1.0-SNAPSHOT"));
    }

    /** @return 当前构建打包的基础 HTTP 契约 */
    @GetMapping(value = "/openapi.json", produces = MediaType.APPLICATION_JSON_VALUE)
    public byte[] openapi() { return foundationOpenapi; }

    /** @return 当前构建打包的身份、主机及探针 HTTP 契约 */
    @GetMapping(value = "/openapi/identity-hosts.json", produces = MediaType.APPLICATION_JSON_VALUE)
    public byte[] identityHostsOpenapi() { return identityHostsOpenapi; }
}
