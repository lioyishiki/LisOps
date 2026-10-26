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

@Configuration
@EnableWebSocket
@EnableConfigurationProperties(AgentServiceProperties.class)
public class AgentWebSocketConfiguration implements WebSocketConfigurer {
    private final AgentSocketHandler sockets;
    private final AgentCredentialVerifier credentials;
    private final GatewayMetrics metrics;
    public AgentWebSocketConfiguration(AgentSocketHandler sockets, AgentCredentialVerifier credentials, GatewayMetrics metrics) {
        this.sockets = sockets; this.credentials = credentials; this.metrics = metrics;
    }
    @Override public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        registry.addHandler(sockets, "/agent/v1/connect").addInterceptors(new AgentHandshakeInterceptor(credentials, metrics));
    }
    @Bean public ServletServerContainerFactoryBean agentWebSocketContainer() {
        var container = new ServletServerContainerFactoryBean();
        container.setMaxTextMessageBufferSize(FrameSizeGuard.MAX_BYTES);
        container.setMaxBinaryMessageBufferSize(FrameSizeGuard.MAX_BYTES);
        container.setMaxSessionIdleTimeout(45000L);
        container.setAsyncSendTimeout(5000L);
        return container;
    }
    @Bean public static Jackson2ObjectMapperBuilderCustomizer strictAgentJson() {
        return builder -> builder.featuresToEnable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES,
                DeserializationFeature.FAIL_ON_TRAILING_TOKENS, JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
    }
}
