package io.lisops.foundation.http;

import java.io.IOException;
import java.time.Duration;
import okhttp3.OkHttpClient;
import okhttp3.Request;

public final class BoundedHttpTransport implements AutoCloseable {
    private final OkHttpClient transport;
    private final int maximumBodyBytes;

    public BoundedHttpTransport(Duration timeout, Duration connectTimeout, int maximumBodyBytes) {
        this.maximumBodyBytes = maximumBodyBytes;
        transport = new OkHttpClient.Builder().callTimeout(timeout).connectTimeout(connectTimeout)
                .readTimeout(timeout).writeTimeout(timeout).retryOnConnectionFailure(false)
                .followRedirects(false).followSslRedirects(false).build();
    }

    public record BoundedResponse(int statusCode, byte[] body) {}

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

    @Override public void close() {
        transport.dispatcher().cancelAll();
        transport.dispatcher().executorService().shutdownNow();
        transport.connectionPool().evictAll();
    }
}
