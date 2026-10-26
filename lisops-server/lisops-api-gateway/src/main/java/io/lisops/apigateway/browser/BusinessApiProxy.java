package io.lisops.apigateway.browser;

import io.lisops.foundation.http.ApiException;
import io.lisops.foundation.http.RequestContext;
import io.lisops.foundation.registry.ServiceRegistry;
import io.lisops.foundation.security.BrowserSecurityProperties;
import jakarta.annotation.PreDestroy;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.time.Duration;
import java.util.Set;
import com.alibaba.nacos.api.exception.NacosException;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class BusinessApiProxy {
    private static final Set<String> REQUEST_HEADERS = Set.of("Cookie", "Content-Type", "Origin", "X-CSRF-Token");
    private final ServiceRegistry registry;
    private final BrowserSecurityProperties properties;
    private final OkHttpClient transport = new OkHttpClient.Builder().callTimeout(Duration.ofSeconds(5))
            .connectTimeout(Duration.ofSeconds(1)).followRedirects(false).followSslRedirects(false)
            .retryOnConnectionFailure(false).build();

    public BusinessApiProxy(ServiceRegistry registry, BrowserSecurityProperties properties) {
        this.registry = registry; this.properties = properties;
    }

    @RequestMapping({"/api/v1/auth/**", "/api/v1/users/**", "/api/v1/roles/**", "/api/v1/permissions",
            "/api/v1/hosts/**", "/api/v1/host-groups/**", "/api/v1/audit-events/**", "/api/v1/agents/**"})
    public void forward(HttpServletRequest incoming, HttpServletResponse outgoing) throws IOException {
        byte[] content = incoming.getInputStream().readNBytes(65537);
        if (content.length > 65536) throw new ApiException("INVALID_ARGUMENT", "请求超过大小限制", HttpStatus.BAD_REQUEST);
        Request request = upstreamRequest(incoming, content);
        try (var upstream = transport.newCall(request).execute()) {
            if (upstream.body() == null) throw unavailable();
            byte[] response = upstream.body().byteStream().readNBytes(1048577);
            if (response.length > 1048576) throw unavailable();
            outgoing.setStatus(upstream.code());
            for (String name : Set.of("Set-Cookie", "Content-Type", "Cache-Control", "Content-Disposition", "X-Content-Type-Options")) {
                for (String header : upstream.headers(name)) outgoing.addHeader(name, header);
            }
            outgoing.getOutputStream().write(response);
        } catch (IOException unavailable) { throw unavailable(); }
    }

    private Request upstreamRequest(HttpServletRequest incoming, byte[] content) {
        java.util.List<com.alibaba.nacos.api.naming.pojo.Instance> instances;
        try { instances = registry.instances("control-plane"); }
        catch (NacosException unavailable) { throw unavailable(); }
        if (instances.isEmpty()) throw unavailable();
        var instance = instances.getFirst();
        URI endpoint = endpoint(incoming, instance.getIp(), instance.getPort());
        var builder = new Request.Builder().url(endpoint.toString());
        for (String name : REQUEST_HEADERS) if (incoming.getHeader(name) != null) builder.header(name, incoming.getHeader(name));
        builder.header("X-Lisops-Service-Token", properties.serviceToken())
                .header("X-Lisops-Client-Address", incoming.getRemoteAddr())
                .header("traceparent", RequestContext.current().traceparent())
                .header("X-Request-Id", RequestContext.current().requestId());
        RequestBody body = Set.of("GET", "HEAD").contains(incoming.getMethod()) ? null
                : RequestBody.create(content, MediaType.get("application/json"));
        return builder.method(incoming.getMethod(), body).build();
    }

    private URI endpoint(HttpServletRequest incoming, String hostname, int port) {
        String query = incoming.getQueryString();
        if (query != null && query.length() > 4096) throw new ApiException("INVALID_ARGUMENT", "请求超过大小限制", HttpStatus.BAD_REQUEST);
        try {
            URI origin = new URI(properties.localLoopbackHttp() ? "http" : "https", null, hostname, port, null, null, null);
            return URI.create(origin.toString() + incoming.getRequestURI() + (query == null ? "" : "?" + query));
        }
        catch (URISyntaxException invalid) { throw new ApiException("INVALID_ARGUMENT", "请求参数格式错误", HttpStatus.BAD_REQUEST); }
    }
    private static ApiException unavailable() { return new ApiException("ROUTE_UNAVAILABLE", "服务暂时不可用", HttpStatus.SERVICE_UNAVAILABLE); }
    @PreDestroy public void close() { transport.dispatcher().executorService().shutdownNow(); transport.connectionPool().evictAll(); }
}
