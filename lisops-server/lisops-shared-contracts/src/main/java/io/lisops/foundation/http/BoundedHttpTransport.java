package io.lisops.foundation.http;

import java.io.IOException;
import java.time.Duration;
import okhttp3.OkHttpClient;
import okhttp3.Request;

/** 提供总调用期限、响应体限长且禁止重试和重定向的 HTTP 传输边界。 */
public final class BoundedHttpTransport implements AutoCloseable {
    private final OkHttpClient transport;
    private final int maximumBodyBytes;

    /**
     * 配置总期限、连接期限和响应字节上限，避免慢响应体绕过调用预算。
     *
     * @param timeout 包含读取响应体在内的完整 HTTP 调用期限
     * @param connectTimeout HTTP 建立连接的最长等待时间
     * @param maximumBodyBytes 可完整读取的 HTTP 响应正文最大字节数
     */
    public BoundedHttpTransport(Duration timeout, Duration connectTimeout, int maximumBodyBytes) {
        this.maximumBodyBytes = maximumBodyBytes;
        transport = new OkHttpClient.Builder().callTimeout(timeout).connectTimeout(connectTimeout)
                .readTimeout(timeout).writeTimeout(timeout).retryOnConnectionFailure(false)
                .followRedirects(false).followSslRedirects(false).build();
    }

    /**
     * 有界传输返回的状态码与已验证大小的响应字节。
     *
     * @param statusCode 上游 HTTP 响应状态码
     * @param body 已通过长度校验的完整 HTTP 响应字节
     */
    public record BoundedResponse(int statusCode, byte[] body) {}

    /**
     * 在关闭响应资源的同时读取至大小上限加一字节，覆盖已知长度与分块超限场景。
     *
     * @param request 已经构造完成的目标 HTTP 请求
     * @return 包含响应状态及不超过配置字节上限的完整正文，不为 null
     * @throws IOException 调用超时、传输失败、响应正文缺失或实际正文超过字节上限
     */
    public BoundedResponse exchange(Request request) throws IOException {
        try (var response = transport.newCall(request).execute()) {
            var body = response.body();
            if (body == null) throw new IOException("HTTP_RESPONSE_BODY_MISSING");
            if (body.contentLength() > maximumBodyBytes) throw new IOException("HTTP_RESPONSE_TOO_LARGE");
            byte[] content = body.byteStream().readNBytes(maximumBodyBytes + 1);
            if (content.length > maximumBodyBytes) throw new IOException("HTTP_RESPONSE_TOO_LARGE");
            return new BoundedResponse(response.code(), content);
        }
    }

    /** 取消未完成请求，停止执行线程并清空连接池。 */
    @Override public void close() {
        transport.dispatcher().cancelAll();
        transport.dispatcher().executorService().shutdownNow();
        transport.connectionPool().evictAll();
    }
}
