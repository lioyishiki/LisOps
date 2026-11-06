package io.lisops.foundation.remote;

import org.springframework.cloud.openfeign.EnableFeignClients;
import org.springframework.context.annotation.Configuration;

/** 各运行角色仅显式装配自身实际使用的任务客户端。 */
public final class TaskRemoteConfiguration {
    /** 禁止实例化配置容器。 */
    private TaskRemoteConfiguration() {}

    /** 工人调用控制面领取及网关首跳派发。 */
    @Configuration(proxyBeanMethods = false)
    @EnableFeignClients(clients = {TaskRemoteApis.Control.class, TaskRemoteApis.Gateway.class})
    public static class Worker {}

    /** 网关提交执行事实，并向精确连接归属实例转发。 */
    @Configuration(proxyBeanMethods = false)
    @EnableFeignClients(clients = {TaskRemoteApis.Control.class, TaskRemoteApis.Owner.class})
    public static class Gateway {}
}
