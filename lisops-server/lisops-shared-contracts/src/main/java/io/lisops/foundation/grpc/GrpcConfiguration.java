package io.lisops.foundation.grpc;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/** 启用 AI gRPC 双向 TLS 证书配置绑定。 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(GrpcTlsProperties.class)
public class GrpcConfiguration {}
