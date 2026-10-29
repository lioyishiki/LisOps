package io.lisops.controlplane.agents.service;

import io.lisops.controlplane.agents.dto.AgentTypes;

/** 定义当前连接心跳、关闭和在线巡查的调用合同，执行与事务由实现承担。 */
public interface AgentPresenceService {

    /**
     * 仅接受身份、连接代际、平台和租约均有效的心跳，使用服务端接收时间确认上线。
     *
     * @param request 带连接栅栏、平台及基础采集信息的心跳请求
     * @return 心跳是否被接受、最近有效接收时刻及当前在线状态
     */
    AgentTypes.Heartbeat heartbeat(AgentTypes.HeartbeatRequest request);

    /**
     * 核对当前连接栅栏后转为离线，过时连接关闭请求不影响新连接。
     *
     * @param request 包含当前连接栅栏和断开原因的关闭请求
     * @return 该关闭请求是否仍匹配并作用于当前连接
     */
    AgentTypes.Accepted close(AgentTypes.Close request);

    /**
     * 核对数据库身份是否仍与网关持有的连接身份一致。
     *
     * @param request 带当前凭据和连接栅栏的复核请求
     * @return 连接仍匹配当前恢复代际、凭据版本和网关身份时为 true
     */
    boolean validate(AgentTypes.Validation request);

    /**
     * 要求调用方已有事务，使凭据变化产生的状态事件与身份写入一同提交。
     * @param change 不含秘密的原连接、前后状态及平台时刻
     */
    void identityChanged(AgentTypes.PresenceChange change);

    /** 巡查所有持久化在线记录，按恢复代际、心跳时限和路由租约确定离线原因。 */
    void reconcile();
}
