package io.lisops.controlplane.alerts.integration;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.lisops.controlplane.alerts.dto.AlertPublishCoordinates;
import io.lisops.controlplane.alerts.dto.AlertPublishLease;
import io.lisops.controlplane.messaging.integration.ReliableBroker;
import io.lisops.foundation.config.RuntimeProperties;
import io.lisops.foundation.integration.DependencyProperties;
import java.io.IOException;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/** 告警业务薄适配，任务与告警共享唯一的 Spring AMQP 有序联合确认实现。 */
@Component
public class AlertBroker {
    private final ReliableBroker broker;
    /**
     * 注入共享官方消息适配。
     * @param broker 通用有序发布边界
     */
    @Autowired public AlertBroker(ReliableBroker broker) { this.broker=broker; }
    /**
     * 为独立集成验证绑定自己的消息与管理边界，不改变既有测试合同。
     * @param runtime 环境
     * @param dependencies 外部消息配置
     * @param json JSON
     * @param template 官方模板
     * @param endpoint 管理原点
     */
    public AlertBroker(RuntimeProperties runtime,DependencyProperties dependencies,ObjectMapper json,RabbitTemplate template,String endpoint) {
        this(new ReliableBroker(runtime,dependencies,json,template,endpoint));
    }
    /** 保持告警原有结果合同，拒绝互相矛盾的成功事实。 */
    public record Outcome(boolean published,boolean returned,Boolean confirmed,String reason) {
        /** 成功必须同时具备ACK、无return及明确有序结果。 */
        public Outcome {
            if(published&&(returned||!Boolean.TRUE.equals(confirmed)||!"ACK_ROUTED".equals(reason)))
                throw new IllegalArgumentException("Published requires an unreturned ordered ACK");
        }
    }
    /**
     * 将告警租约投影到共享发布合同。
     * @param pending 原告警租约
     * @param persist 坐标持久化回调
     * @return 有序联合结果
     */
    public Outcome publish(AlertPublishLease pending,Consumer<AlertPublishCoordinates> persist) {
        var lease=new ReliableBroker.Pending(pending.eventId(),pending.attemptId(),pending.payload(),ReliableBroker.Destination.ALERTS);
        var outcome=broker.publish(lease,coordinates->persist.accept(new AlertPublishCoordinates(coordinates.generation(),coordinates.sequence())));
        return new Outcome(outcome.published(),outcome.returned(),outcome.confirmed(),outcome.reason());
    }
    /**
     * 检查原告警实际拓扑。
     * @return 真实拓扑是否匹配
     * @throws IOException 管理事实不可用
     * @throws TimeoutException 探测期限
     */
    public boolean topologyAvailable() throws IOException,TimeoutException {return broker.topologyAvailable(ReliableBroker.Destination.ALERTS);}
    /**
     * 返回原环境队列。
     * @return 环境告警队列
     */
    public String queue() {return broker.queue(ReliableBroker.Destination.ALERTS);}
    /** 释放独立验证的管理HTTP资源，共享框架资源仍由官方生命周期拥有。 */
    public void close() {broker.close();}
}
