package io.lisops.controlplane.infrastructure.storage;

import io.lisops.foundation.health.DependencyProbe;
import io.lisops.foundation.integration.DependencyProperties;
import io.minio.MinioClient;
import okhttp3.OkHttpClient;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

/** 统一控制面对象存储客户端及关闭责任，基础夹具和证据业务仅保留各自的访问约束。 */
@Configuration(proxyBeanMethods = false)
@Import({ObjectStorage.class, ObjectFixtureController.class})
public class ObjectStorageConfiguration {
    /**
     * 在分配客户端资源前验证本服务实际使用的对象存储配置。
     *
     * @param dependencies 外部注入的对象存储地址、身份和有界超时
     * @throws IllegalArgumentException 对象存储配置缺失或违反原有参数约束
     */
    public ObjectStorageConfiguration(DependencyProperties dependencies) { dependencies.validateStore(); }

    /**
     * 以 SDK 管理传输资源，由 Spring 容器在停机时关闭唯一客户端。
     *
     * @param dependencies 已验证的外部对象存储配置
     * @return 基础夹具和证据业务共享的 MinIO 官方客户端
     */
    @Bean(destroyMethod = "close")
    public MinioClient minioClient(DependencyProperties dependencies) {
        var configuration = dependencies.store();
        var transport = new OkHttpClient.Builder().callTimeout(configuration.timeout())
                .connectTimeout(configuration.timeout()).readTimeout(configuration.timeout()).build();
        return MinioClient.builder().endpoint(configuration.endpoint().toString())
                .credentials(configuration.accessKey(), configuration.secretKey()).httpClient(transport, true).build();
    }

    /**
     * 保留控制面就绪状态中的对象存储探测名称及真实访问检查。
     *
     * @param storage 保留项目桶名、相对路径和基础大小约束的存储视图
     * @return 通过共享客户端执行访问检查的 objects 探测
     */
    @Bean
    @ConditionalOnProperty(name = "lisops.role", havingValue = "control-plane")
    DependencyProbe objectStoreProbe(ObjectStorage storage) {
        return new DependencyProbe("objects", storage::available);
    }
}
