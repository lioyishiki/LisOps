package io.lisops.controlplane.agents.integration;

import io.lisops.controlplane.agents.service.AgentPresenceService;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** 定时核对心跳和路由，将失效的在线记录转为离线。 */
@Component
public class AgentOfflineScanner {
    private final AgentPresenceService presence;
    /**
     * 注入在线归并服务，供定时任务调用。
     *
     * @param presence 基于服务端心跳与路由权威维护在线状态的服务
     */
    public AgentOfflineScanner(AgentPresenceService presence) { this.presence=presence; }
    /** 按配置周期触发在线归并，清理超时心跳或失效连接路由。 */
    @Scheduled(fixedDelay=10000)
    public void scan() { presence.reconcile(); }
}
