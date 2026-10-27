package io.lisops.taskworker;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.boot.autoconfigure.flyway.FlywayAutoConfiguration;

/** 后台任务服务启动入口，装配持久化和基础消息消费组件。 */
@SpringBootApplication(scanBasePackages = "io.lisops", exclude = {DataSourceAutoConfiguration.class, FlywayAutoConfiguration.class})
public class TaskWorkerApplication {
    /**
     * 启动 Spring Boot 任务服务，由调度器维护消息消费者。
     *
     * @param args 传递给 Spring Boot 的命令行启动选项
     */
    public static void main(String[] args) {
        SpringApplication.run(TaskWorkerApplication.class, args);
    }
}
