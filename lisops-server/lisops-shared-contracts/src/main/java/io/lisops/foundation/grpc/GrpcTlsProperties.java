package io.lisops.foundation.grpc;

import java.nio.file.Path;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** AI gRPC 客户端证书、私钥及受信证书包的外部文件路径。 */
@ConfigurationProperties("lisops.ai.tls")
public record GrpcTlsProperties(Path certificateFile, Path privateKeyFile, Path trustBundleFile) {}
