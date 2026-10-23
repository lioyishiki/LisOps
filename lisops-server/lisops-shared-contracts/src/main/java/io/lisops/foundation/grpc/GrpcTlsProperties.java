package io.lisops.foundation.grpc;

import java.nio.file.Path;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("lisops.ai.tls")
public record GrpcTlsProperties(Path certificateFile, Path privateKeyFile, Path trustBundleFile) {}
