package io.lisops.apigateway;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.boot.autoconfigure.flyway.FlywayAutoConfiguration;

/** 浏览器 API 网关启动入口，装配请求边界和业务转发组件。 */
@SpringBootApplication(scanBasePackages = "io.lisops", exclude = {DataSourceAutoConfiguration.class, FlywayAutoConfiguration.class})
public class ApiGatewayApplication {
    /**
     * 启动 Spring Boot API 网关并加载共享基础组件。
     *
     * @param args 传递给 Spring Boot 的命令行启动选项
     */
    public static void main(String[] args) {
        SpringApplication.run(ApiGatewayApplication.class, args);
    }
}
