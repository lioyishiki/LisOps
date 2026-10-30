package io.lisops.controlplane.infrastructure.ai;

import java.nio.file.Path;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * AI gRPC 客户端证书、私钥及受信证书包的外部文件路径。
 *
 * @param certificateFile 外部提供的客户端证书文件路径
 * @param privateKeyFile 外部提供的客户端私钥路径，禁止提交文件内容
 * @param trustBundleFile 用于验证 AI 服务端证书的信任包路径
 */
@ConfigurationProperties("lisops.ai.tls")
public record GrpcTlsProperties(Path certificateFile, Path privateKeyFile, Path trustBundleFile) {}
