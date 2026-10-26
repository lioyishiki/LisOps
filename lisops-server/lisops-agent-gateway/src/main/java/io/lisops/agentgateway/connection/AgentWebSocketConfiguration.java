package io.lisops.agentgateway.connection;

import io.lisops.agentgateway.auth.AgentCredentialVerifier;
import io.lisops.agentgateway.auth.AgentHandshakeInterceptor;
import io.lisops.agentgateway.protocol.FrameSizeGuard;
import io.lisops.foundation.agent.AgentServiceProperties;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.autoconfigure.jackson.Jackson2ObjectMapperBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;
import org.springframework.web.socket.server.standard.ServletServerContainerFactoryBean;

/** 注册探针 WebSocket 入口、握手校验及容器和 JSON 解析边界。 */
@Configuration
@EnableWebSocket
@EnableConfigurationProperties(AgentServiceProperties.class)
public class AgentWebSocketConfiguration implements WebSocketConfigurer {
    private final AgentSocketHandler sockets;
    private final AgentCredentialVerifier credentials;
    private final GatewayMetrics metrics;
    /**
     * 注入连接处理器、凭据验证器和指标组件以配置握手入口。
     *
     * @param sockets 接管探针 WebSocket 生命周期及消息的处理器
     * @param credentials 握手阶段的探针身份和连接代次验证器
     * @param metrics 探针连接、心跳及固定拒绝原因的指标出口
     */
    public AgentWebSocketConfiguration(AgentSocketHandler sockets, AgentCredentialVerifier credentials, GatewayMetrics metrics) {
        this.sockets = sockets; this.credentials = credentials; this.metrics = metrics;
    }
    /**
     * 将探针连接路径绑定到处理器，并在升级协议前校验身份。
     *
     * @param registry Spring WebSocket 路径及握手拦截器注册表
     */
    @Override public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        registry.addHandler(sockets, "/agent/v1/connect").addInterceptors(new AgentHandshakeInterceptor(credentials, metrics));
    }
    /**
     * 设置容器帧缓冲、空闲期限和发送超时，约束连接资源使用。
     *
     * @return 已设置帧缓冲、空闲及发送超时的 Servlet WebSocket 容器工厂
     */
    @Bean public ServletServerContainerFactoryBean agentWebSocketContainer() {
        var container = new ServletServerContainerFactoryBean();
        container.setMaxTextMessageBufferSize(FrameSizeGuard.MAX_BYTES);
        container.setMaxBinaryMessageBufferSize(FrameSizeGuard.MAX_BYTES);
        container.setMaxSessionIdleTimeout(45000L);
        container.setAsyncSendTimeout(5000L);
        return container;
    }
    /**
     * 启用未知字段、尾随内容与重复键拒绝；静态工厂避免配置类循环依赖。
     *
     * @return 启用未知字段、尾随内容和重复键拒绝的 Jackson 定制器
     */
    @Bean public static Jackson2ObjectMapperBuilderCustomizer strictAgentJson() {
        return builder -> builder.featuresToEnable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES,
                DeserializationFeature.FAIL_ON_TRAILING_TOKENS, JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
    }
}
