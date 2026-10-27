package io.lisops.agentgateway;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.boot.autoconfigure.flyway.FlywayAutoConfiguration;

/** 探针网关启动入口，加载共享基础设施和探针连接组件。 */
@SpringBootApplication(scanBasePackages = "io.lisops", exclude = {DataSourceAutoConfiguration.class, FlywayAutoConfiguration.class})
public class AgentGatewayApplication {
    /**
     * 启动 Spring Boot 探针网关并交由容器管理连接生命周期。
     *
     * @param args 传递给 Spring Boot 的命令行启动选项
     */
    public static void main(String[] args) {
        SpringApplication.run(AgentGatewayApplication.class, args);
    }
}
