package io.lisops.foundation.autoconfigure;

import io.lisops.foundation.health.DependencyProbe;
import io.lisops.foundation.integration.DependencyProperties;
import io.lisops.foundation.integration.ObjectFixtureController;
import io.lisops.foundation.integration.ObjectStorage;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;

/** 装配受路径边界保护的对象存储与健康探测。 */
@AutoConfiguration(after = PlatformAutoConfiguration.class)
@Import({
        ObjectStorage.class,
        ObjectFixtureController.class
})
public class ObjectStorageAutoConfiguration {
    /**
     * 仅校验本模块实际启用的外部设施，未选择设施不参与启动裁决。
     *
     * @param dependencies 外部注入的设施配置，不公开认证材料
     */
    public ObjectStorageAutoConfiguration(DependencyProperties dependencies) { dependencies.validateStore(); }

    /**
     * 为控制面检查对象存储访问能力。
     *
     * @param storage 只允许项目作用域桶和相对路径的对象存储客户端
     * @return 验证对象存储访问能力的 objects 探测
     */
    @Bean
    @ConditionalOnProperty(name = "lisops.role", havingValue = "control-plane")
    DependencyProbe objectStoreProbe(ObjectStorage storage) {
        return new DependencyProbe("objects", storage::available);
    }
}
