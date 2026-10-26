package io.lisops.controlplane;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.boot.autoconfigure.flyway.FlywayAutoConfiguration;

/** 启动 LisOps 控制面及其业务组件。 */
@SpringBootApplication(scanBasePackages = "io.lisops", exclude = {DataSourceAutoConfiguration.class, FlywayAutoConfiguration.class})
public class ControlPlaneApplication {
    /**
     * 启动 Spring Boot 控制面应用及自动配置的业务服务。
     *
     * @param args 传入 Spring Boot 的启动参数
     */
    public static void main(String[] args) {
        SpringApplication.run(ControlPlaneApplication.class, args);
    }
}
