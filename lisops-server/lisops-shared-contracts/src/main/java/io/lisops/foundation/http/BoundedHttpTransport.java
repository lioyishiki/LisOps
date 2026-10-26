package io.lisops.foundation.http;

import java.io.IOException;
import java.time.Duration;
import okhttp3.OkHttpClient;
import okhttp3.Request;

/** 提供总调用期限、响应体限长且禁止重试和重定向的 HTTP 传输边界。 */
public final class BoundedHttpTransport implements AutoCloseable {
    private final OkHttpClient transport;
    private final int maximumBodyBytes;

    /** 配置总期限、连接期限和响应字节上限，避免慢响应体绕过调用预算。 */
    public BoundedHttpTransport(Duration timeout, Duration connectTimeout, int maximumBodyBytes) {
        this.maximumBodyBytes = maximumBodyBytes;
        transport = new OkHttpClient.Builder().callTimeout(timeout).connectTimeout(connectTimeout)
                .readTimeout(timeout).writeTimeout(timeout).retryOnConnectionFailure(false)
                .followRedirects(false).followSslRedirects(false).build();
    }

    /** 有界传输返回的状态码与已验证大小的响应字节。 */
    public record BoundedResponse(int statusCode, byte[] body) {}

    /** 在关闭响应资源的同时读取至大小上限加一字节，覆盖已知长度与分块超限场景。 */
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
