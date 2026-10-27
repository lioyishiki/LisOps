package io.lisops.apigateway.browser;

import com.alibaba.nacos.api.exception.NacosException;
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
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 转发浏览器业务 API 到控制面，以允许列表传播头并由网关注入可信服务身份。 */
@RestController
public class BusinessApiProxy {
    private static final Set<String> REQUEST_HEADERS = Set.of("Cookie", "Content-Type", "Origin", "X-CSRF-Token");
    private final ServiceRegistry registry;
    private final BrowserSecurityProperties properties;
    private final OkHttpClient transport = new OkHttpClient.Builder().callTimeout(Duration.ofSeconds(5))
            .connectTimeout(Duration.ofSeconds(1)).followRedirects(false).followSslRedirects(false)
            .retryOnConnectionFailure(false).build();
    private final OkHttpClient evidenceTransport = transport.newBuilder().callTimeout(Duration.ofSeconds(13)).build();

    /**
     * 注入控制面服务发现和浏览器边界配置。
     *
     * @param registry 按当前环境注册及发现健康服务实例的组件
     * @param properties 精确来源、Cookie 策略及外部可信恢复配置
     */
    public BusinessApiProxy(ServiceRegistry registry, BrowserSecurityProperties properties) {
        this.registry = registry; this.properties = properties;
    }

    /**
     * 限制请求和响应体大小，转发允许的业务路径及响应头，并统一上游不可用错误。
     *
     * @param incoming 需要由当前边界验证的原始 Servlet 请求
     * @param outgoing 浏览器响应，上游仅允许的状态、头和有界正文可写入
     * @throws IOException 网络、请求正文或受控资源读取失败
     * @throws ApiException 浏览器正文超限，或上游无正文、正文超限及路由传输失败
     */
    @RequestMapping({"/api/v1/auth/**", "/api/v1/users/**", "/api/v1/roles/**", "/api/v1/permissions",
            "/api/v1/hosts/**", "/api/v1/host-groups/**", "/api/v1/audit-events/**", "/api/v1/agents/**",
            "/api/v1/metrics/**", "/api/v1/alert-rules/**", "/api/v1/alerts/**", "/api/v1/notifications/**", "/api/v1/evidence/**"})
    public void forward(HttpServletRequest incoming, HttpServletResponse outgoing) throws IOException {
        byte[] content = incoming.getInputStream().readNBytes(65537);
        if (content.length > 65536) throw new ApiException("INVALID_ARGUMENT", "请求超过大小限制", HttpStatus.BAD_REQUEST);
        Request request = upstreamRequest(incoming, content);
        boolean diagnostic = incoming.getRequestURI().contains("/evidence") || incoming.getRequestURI().endsWith("/diagnostic-query");
        // 诊断包含最多十秒的在线采集期限，使用独立预算；普通查询保留原有较短期限。
        try (var upstream = (diagnostic ? evidenceTransport : transport).newCall(request).execute()) {
            if (upstream.body() == null) throw unavailable();
            int maximumResponse = incoming.getRequestURI().matches("/api/v1/hosts/[a-fA-F0-9-]{36}/metrics/query") ? 16777216 : 1048576;
            byte[] response = upstream.body().byteStream().readNBytes(maximumResponse + 1);
            if (response.length > maximumResponse) throw unavailable();
            outgoing.setStatus(upstream.code());
            for (String name : Set.of("Set-Cookie", "Content-Type", "Cache-Control", "Content-Disposition", "X-Content-Type-Options")) {
                for (String header : upstream.headers(name)) outgoing.addHeader(name, header);
            }
            outgoing.getOutputStream().write(response);
        } catch (IOException unavailable) { throw unavailable(); }
    }

    /**
     * 发现控制面后构造请求，仅复制允许头，并覆盖可信服务和客户端来源信息。
     *
     * @param incoming 需要由当前边界验证的原始 Servlet 请求
     * @param content 已完成大小检查的原始 JSON 请求字节，不重新解释业务字段
     * @return 仅含允许头和网关注入可信服务身份的上游 HTTP 请求
     * @throws ApiException 服务发现失败或没有健康控制面实例
     */
    private Request upstreamRequest(HttpServletRequest incoming, byte[] content) {
        java.util.List<com.alibaba.nacos.api.naming.pojo.Instance> instances;
        try { instances = registry.instances("control-plane"); }
        catch (NacosException unavailable) { throw unavailable(); }
        if (instances.isEmpty()) throw unavailable();
        var instance = instances.getFirst();
        URI endpoint = endpoint(incoming, instance.getIp(), instance.getPort());
        var builder = new Request.Builder().url(endpoint.toString());
        // 只传播浏览器契约所需头；服务身份和客户端地址由本网关注入，不能接受客户端冒充。
        for (String name : REQUEST_HEADERS) if (incoming.getHeader(name) != null) builder.header(name, incoming.getHeader(name));
        builder.header("X-Lisops-Service-Token", properties.serviceToken())
                .header("X-Lisops-Client-Address", incoming.getRemoteAddr())
                .header("traceparent", RequestContext.current().traceparent())
                .header("X-Request-Id", RequestContext.current().requestId());
        RequestBody body = Set.of("GET", "HEAD").contains(incoming.getMethod()) ? null
                : RequestBody.create(content, MediaType.get("application/json"));
        return builder.method(incoming.getMethod(), body).build();
    }

    /**
     * 基于发现的服务地址构造目标 URL，限制查询串长度并按本地模式选择传输协议。
     *
     * @param incoming 需要由当前边界验证的原始 Servlet 请求
     * @param hostname 目标服务主机名，不从浏览器请求选择任意目标
     * @param port 目标 TCP 端口，应在 1 到 65535 之间
     * @return 保留受限业务路径及查询串的发现实例 HTTP(S) 地址
     * @throws ApiException 查询串超限，或发现地址及路径不能组成合法 URI
     */
    private URI endpoint(HttpServletRequest incoming, String hostname, int port) {
        String query = incoming.getQueryString();
        if (query != null && query.length() > 4096) throw new ApiException("INVALID_ARGUMENT", "请求超过大小限制", HttpStatus.BAD_REQUEST);
        try {
            URI origin = new URI(properties.localLoopbackHttp() ? "http" : "https", null, hostname, port, null, null, null);
            return URI.create(origin.toString() + incoming.getRequestURI() + (query == null ? "" : "?" + query));
        }
        catch (URISyntaxException invalid) { throw new ApiException("INVALID_ARGUMENT", "请求参数格式错误", HttpStatus.BAD_REQUEST); }
    }
    /**
     * 返回稳定路由不可用错误，不泄露上游地址或响应细节。
     *
     * @return 固定 ROUTE_UNAVAILABLE 服务不可用异常，尚未抛出
     */
    private static ApiException unavailable() { return new ApiException("ROUTE_UNAVAILABLE", "服务暂时不可用", HttpStatus.SERVICE_UNAVAILABLE); }
    /** 停止 HTTP 调度线程并回收连接池。 */
    @PreDestroy public void close() { transport.dispatcher().cancelAll(); transport.dispatcher().executorService().shutdownNow(); transport.connectionPool().evictAll(); }
}
