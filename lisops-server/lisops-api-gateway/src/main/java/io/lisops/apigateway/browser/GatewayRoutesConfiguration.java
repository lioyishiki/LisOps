package io.lisops.apigateway.browser;

import io.lisops.foundation.config.RuntimeProperties;
import io.lisops.foundation.security.BrowserSecurityProperties;
import io.netty.channel.ChannelOption;
import org.springframework.cloud.gateway.config.HttpClientCustomizer;
import org.springframework.cloud.gateway.route.RouteLocator;
import org.springframework.cloud.gateway.route.builder.RouteLocatorBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpMethod;

/** 使用官方路由、响应式负载均衡和 Reactor Netty 执行代理，项目仅追加边界策略。 */
@Configuration(proxyBeanMethods = false)
public class GatewayRoutesConfiguration {
    /**
     * 以官方 Path 谓词限定浏览器业务入口，实例身份和内部探针不参与代理。
     *
     * @param builder 官方 Gateway 路由构建器
     * @param runtime 环境隔离服务名配置
     * @param security 生产 TLS 与本地回环 HTTP 策略
     * @return 由官方负载均衡发现控制面的业务路由
     */
    @Bean
    public RouteLocator businessApiRoutes(RouteLocatorBuilder builder, RuntimeProperties runtime,
                                          BrowserSecurityProperties security) {
        return builder.routes().route("business-api", route -> route.path(false,
                "/api/v1/permissions", "/api/v1/auth", "/api/v1/auth/**", "/api/v1/users", "/api/v1/users/**",
                "/api/v1/roles", "/api/v1/roles/**", "/api/v1/hosts", "/api/v1/hosts/**",
                "/api/v1/host-groups", "/api/v1/host-groups/**", "/api/v1/audit-events", "/api/v1/audit-events/**",
                "/api/v1/agents", "/api/v1/agents/**", "/api/v1/metrics", "/api/v1/metrics/**",
                "/api/v1/alert-rules", "/api/v1/alert-rules/**", "/api/v1/alerts", "/api/v1/alerts/**",
                "/api/v1/tasks", "/api/v1/tasks/**", "/api/v1/schedules", "/api/v1/schedules/**",
                "/api/v1/notifications", "/api/v1/notifications/**", "/api/v1/evidence", "/api/v1/evidence/**")
                .uri(controlService(runtime, security))).build();
    }

    /**
     * 测试夹具仍经过同一官方转发链，生产配置不注册此路由。
     *
     * @param builder 官方 Gateway 路由构建器
     * @param runtime 环境隔离服务名配置
     * @param security 生产 TLS 与本地回环 HTTP 策略
     * @return 仅允许 POST 的合成诊断路由
     */
    @Bean
    @Profile("foundation-test")
    public RouteLocator foundationDiagnosticRoutes(RouteLocatorBuilder builder, RuntimeProperties runtime,
                                                   BrowserSecurityProperties security) {
        return builder.routes().route("foundation-diagnostic", route -> route.method(HttpMethod.POST).and()
                .path(false, "/foundation/ai/diagnose").uri(controlService(runtime, security))).build();
    }

    /**
     * 关闭官方客户端自动重试和重定向，并由官方解压器在实际字节预算前解压响应。
     *
     * @return 不重新发送失败请求的官方客户端定制
     */
    @Bean
    public HttpClientCustomizer gatewayHttpClientCustomizer() {
        return client -> client.disableRetry(true).followRedirect(false).compress(true)
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, 1000);
    }

    /**
     * @param security 只由网关持有的控制面服务身份
     * @return 在官方请求头过滤链末尾执行的允许列表
     */
    @Bean
    public GatewayRequestHeadersFilter gatewayRequestHeadersFilter(BrowserSecurityProperties security) {
        return new GatewayRequestHeadersFilter(security);
    }

    /** @return 在官方响应头过滤链末尾执行的允许列表 */
    @Bean
    public GatewayResponseHeadersFilter gatewayResponseHeadersFilter() {
        return new GatewayResponseHeadersFilter();
    }

    /**
     * 显式 scheme 前缀令官方负载均衡保留所需协议，不依赖发现实例的 isSecure 标记。
     *
     * @param runtime 环境隔离服务名配置
     * @param security 目标传输协议策略
     * @return 官方支持的负载均衡目标 URI
     */
    private static String controlService(RuntimeProperties runtime, BrowserSecurityProperties security) {
        return "lb:" + (security.localLoopbackHttp() ? "http" : "https")
                + "://lisops-" + runtime.environment() + "-control-plane";
    }
}
