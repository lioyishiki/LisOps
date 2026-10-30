package io.lisops.apigateway.browser;

import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferLimitException;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.http.server.reactive.ServerHttpRequestDecorator;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/** 在官方发现和连接之前验证浏览器实际正文与原始查询串预算。 */
@Component
public final class GatewayRequestPolicyFilter implements GlobalFilter, Ordered {
    static final String BODY_LENGTH_ATTRIBUTE = GatewayRequestPolicyFilter.class.getName() + ".bodyLength";

    /** @return 在响应预算和官方路由链之前执行的顺序 */
    @Override public int getOrder() { return -3; }

    /**
     * 空正文与恰好 64 KiB 可转发，未知长度、多一字节和超长查询串同样受限。
     *
     * @param exchange 已经过浏览器安全边界的请求
     * @param chain 官方 Gateway 后续过滤链
     * @return 完成预算检查后才进入发现和转发的异步结果
     */
    @Override public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        String query = exchange.getRequest().getURI().getRawQuery();
        if (query != null && query.length() > 4096) return Mono.error(GatewayPolicies.oversizedRequest());
        return DataBufferUtils.join(exchange.getRequest().getBody(), 65536)
                .map(GatewayRequestPolicyFilter::copyAndRelease).defaultIfEmpty(new byte[0])
                .onErrorMap(DataBufferLimitException.class, oversized -> GatewayPolicies.oversizedRequest())
                .flatMap(content -> forwardBuffered(exchange, chain, content));
    }

    /**
     * GET/HEAD 仍检查收到的正文，但保持既有向上游发送空正文的语义。
     *
     * @param exchange 当前请求与正文分配器
     * @param chain 官方 Gateway 后续过滤链
     * @param content 已验证的实际字节
     * @return 使用已验证正文执行的官方链
     */
    private static Mono<Void> forwardBuffered(ServerWebExchange exchange, GatewayFilterChain chain, byte[] content) {
        var request = exchange.getRequest();
        byte[] forwarded = HttpMethod.GET.equals(request.getMethod()) || HttpMethod.HEAD.equals(request.getMethod())
                ? new byte[0] : content;
        exchange.getAttributes().put(BODY_LENGTH_ATTRIBUTE, forwarded.length);
        ServerHttpRequest bounded = new ServerHttpRequestDecorator(request) {
            /** @return 已验证正文的头，不再信任浏览器声明的长度 */
            @Override public HttpHeaders getHeaders() { return bodyHeaders(request, forwarded.length); }
            /** @return 仅从已验证字节创建的官方正文流 */
            @Override public Flux<DataBuffer> getBody() {
                return forwarded.length == 0 ? Flux.empty()
                        : Flux.defer(() -> Flux.just(exchange.getResponse().bufferFactory().wrap(forwarded)));
            }
        };
        return chain.filter(exchange.mutate().request(bounded).build());
    }

    /**
     * @param request 浏览器请求，仅保留原方法以判断正文合同
     * @param length 实际允许转发的字节数
     * @return 移除不可信传输长度并按既有 JSON 合同重建的只读头
     */
    private static HttpHeaders bodyHeaders(ServerHttpRequest request, int length) {
        HttpHeaders headers = new HttpHeaders();
        headers.putAll(request.getHeaders());
        headers.remove(HttpHeaders.TRANSFER_ENCODING);
        if (HttpMethod.GET.equals(request.getMethod()) || HttpMethod.HEAD.equals(request.getMethod())) {
            headers.remove(HttpHeaders.CONTENT_LENGTH);
        } else {
            headers.setContentLength(length);
            headers.setContentType(MediaType.APPLICATION_JSON);
        }
        return HttpHeaders.readOnlyHttpHeaders(headers);
    }

    /**
     * @param joined 官方有界聚合得到的正文缓冲区
     * @return 脱离池化缓冲区生命周期的正文副本
     */
    private static byte[] copyAndRelease(DataBuffer joined) {
        try {
            byte[] content = new byte[joined.readableByteCount()];
            joined.read(content);
            return content;
        } finally {
            DataBufferUtils.release(joined);
        }
    }
}
