package io.lisops.apigateway.browser;

import io.lisops.foundation.http.ApiException;
import java.util.ArrayList;
import org.reactivestreams.Publisher;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.HttpHeaders;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.http.server.reactive.ServerHttpResponseDecorator;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/** 在官方写出过滤器前安装有界预读，完整上游成功后才向浏览器提交响应。 */
@Component
public final class GatewayResponseBudgetFilter implements GlobalFilter, Ordered {
    /** @return 早于官方 NettyWriteResponseFilter 的顺序，确保其使用有界响应装饰器 */
    @Override public int getOrder() { return -2; }

    /**
     * 上游期限覆盖发现、响应头与全部正文，浏览器自身慢写不计入上游期限。
     *
     * @param exchange 当前官方路由请求
     * @param chain 官方负载均衡及 Reactor Netty 转发链
     * @return 完整预读后写出，或提交前传播统一失败的异步结果
     */
    @Override public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        var response = exchange.getResponse();
        HttpHeaders originalHeaders = snapshot(response.getHeaders());
        var buffered = new BufferedResponse(response, GatewayPolicies.maximumResponse(exchange.getRequest().getURI()));
        return Mono.defer(() -> chain.filter(exchange.mutate().response(buffered).build()))
                .timeout(GatewayPolicies.deadline(exchange.getRequest().getURI()))
                .onErrorMap(Exception.class, failure -> {
                    response.getHeaders().clear();
                    response.getHeaders().putAll(originalHeaders);
                    return failure instanceof ApiException ? failure : GatewayPolicies.unavailable();
                }).then(Mono.defer(buffered::writeBuffered));
    }

    /**
     * @param headers 转发前由本地追踪与浏览器安全链生成的头
     * @return 与后续上游头变更隔离的本地头快照
     */
    private static HttpHeaders snapshot(HttpHeaders headers) {
        HttpHeaders original = new HttpHeaders();
        headers.forEach((name, values) -> original.put(name, new ArrayList<>(values)));
        return original;
    }

    /** 仅暂存脱离池化缓冲区的字节，避免失败后暴露部分 200 或泄漏网络缓冲区。 */
    private static final class BufferedResponse extends ServerHttpResponseDecorator {
        private final int maximum;
        private byte[] content = new byte[0];

        /**
         * @param response 只在完整上游成功后才提交的真实浏览器响应
         * @param maximum 当前路由的实际字节预算
         */
        private BufferedResponse(ServerHttpResponse response, int maximum) {
            super(response);
            this.maximum = maximum;
        }

        /**
         * 空流和恰好预算均可通过，超限或中断由官方 join 释放尚未交付的缓冲区。
         *
         * @param body 官方 Netty 写出过滤器提供的上游响应流
         * @return 只完成预读而不提交浏览器响应的异步结果
         */
        @Override public Mono<Void> writeWith(Publisher<? extends DataBuffer> body) {
            return DataBufferUtils.join(Flux.from(body), maximum).doOnNext(this::storeAndRelease).then();
        }

        /**
         * @param body 官方提供的分组响应流
         * @return 全部分组同样完成有界预读后的结果
         */
        @Override public Mono<Void> writeAndFlushWith(Publisher<? extends Publisher<? extends DataBuffer>> body) {
            return writeWith(Flux.from(body).concatMap(Flux::from));
        }

        /** @return 空响应同样延迟到上游链成功结束后才提交 */
        @Override public Mono<Void> setComplete() { return Mono.empty(); }

        /**
         * @param joined 已通过官方字节预算的完整响应缓冲区
         */
        private void storeAndRelease(DataBuffer joined) {
            try {
                content = new byte[joined.readableByteCount()];
                joined.read(content);
            } finally {
                DataBufferUtils.release(joined);
            }
        }

        /** @return 上游完整成功后的真实浏览器写出结果，不再受上游期限取消 */
        private Mono<Void> writeBuffered() {
            return content.length == 0 ? getDelegate().setComplete()
                    : getDelegate().writeWith(Mono.fromSupplier(() -> bufferFactory().wrap(content)));
        }
    }
}
