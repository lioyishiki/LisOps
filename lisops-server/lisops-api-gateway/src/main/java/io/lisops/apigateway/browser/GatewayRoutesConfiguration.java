package io.lisops.apigateway.browser;

import org.springframework.cloud.gateway.server.mvc.config.GatewayMvcProperties;
import org.springframework.cloud.gateway.server.mvc.handler.ClientHttpRequestFactoryProxyExchange;
import org.springframework.cloud.gateway.server.mvc.handler.ProxyExchange;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.web.servlet.function.RequestPredicate;
import org.springframework.web.servlet.function.RequestPredicates;
import org.springframework.web.servlet.function.RouterFunction;
import org.springframework.web.servlet.function.RouterFunctions;
import org.springframework.web.servlet.function.ServerResponse;

/** 装配官方 Gateway MVC 转发入口，Servlet 安全过滤链继续先于功能路由执行。 */
@Configuration(proxyBeanMethods = false)
public class GatewayRoutesConfiguration {
    /**
     * 官方请求工厂负责 HTTP 转换，项目适配保留正文合同、总期限及字节预算，生命周期由 Spring 管理。
     *
     * @return 与官方代理连接的有界 Spring 请求工厂
     */
    @Bean(destroyMethod = "close")
    public BoundedGatewayRequestFactory gatewayRequestFactory() {
        return new BoundedGatewayRequestFactory();
    }

    /**
     * 由官方代理负责请求复制、响应写出和 Spring 请求生命周期。
     *
     * @param factory 含总期限和有界响应预读的 Spring 请求工厂
     * @param properties Gateway MVC 官方响应及流处理配置
     * @return 官方代理实例，替代手写控制器代理
     */
    @Bean
    public ProxyExchange gatewayProxyExchange(BoundedGatewayRequestFactory factory, GatewayMvcProperties properties) {
        return new ClientHttpRequestFactoryProxyExchange(factory, properties);
    }

    /**
     * 保持现有业务路径集合；目标与头策略由项目边界生成，转发由官方代理执行。
     *
     * @param forwarding 发现、身份及允许头的项目适配
     * @return 浏览器业务功能路由，不包含实例身份及内部探针接口
     */
    @Bean
    public RouterFunction<ServerResponse> businessApiRoutes(GatewayForwardingHandler forwarding) {
        RequestPredicate paths = RequestPredicates.path("/api/v1/permissions");
        for (String group : new String[] {"auth", "users", "roles", "hosts", "host-groups", "audit-events",
                "agents", "metrics", "alert-rules", "alerts", "notifications", "evidence"}) {
            paths = paths.or(RequestPredicates.path("/api/v1/" + group + "/**"));
        }
        return RouterFunctions.route(paths, forwarding::business);
    }

    /**
     * 合成诊断夹具只归 API 网关所有，生产配置不会注册测试路由。
     *
     * @param forwarding 复用同一官方代理和测试专用预算
     * @return foundation-test 配置下的合成诊断路由
     */
    @Bean
    @Profile("foundation-test")
    public RouterFunction<ServerResponse> foundationDiagnosticRoute(GatewayForwardingHandler forwarding) {
        return RouterFunctions.route().POST("/foundation/ai/diagnose", forwarding::diagnose).build();
    }
}
