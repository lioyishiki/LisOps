package io.lisops.controlplane.task.integration;

import io.lisops.controlplane.messaging.integration.ReliableBroker;
import io.lisops.controlplane.task.repository.TaskOutboxRepository;
import io.lisops.foundation.http.ApiException;
import java.io.IOException;
import java.util.concurrent.TimeoutException;
import org.springframework.dao.DataAccessException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** 每轮最多四个同步发布，在途和回调关联由官方模板及固定期限保持有界。 */
@Component
public class TaskOutboxPublisher {
    private static final org.slf4j.Logger LOG=org.slf4j.LoggerFactory.getLogger(TaskOutboxPublisher.class);
    private final TaskOutboxRepository outbox;
    private final ReliableBroker broker;
    /**
     * 注入任务持久意图和告警共用发布器。
     * @param outbox 租约事务
     * @param broker 官方AMQP适配
     */
    public TaskOutboxPublisher(TaskOutboxRepository outbox,ReliableBroker broker) {this.outbox=outbox;this.broker=broker;}
    /** 实际拓扑无法核验时保留消息，不声称路由成功。 */
    @Scheduled(fixedDelay=1000) public void publish() {
        try {publishBounded();}
        catch(DataAccessException|ApiException unavailable) {LOG.warn("task outbox paused category={}",unavailable.getClass().getSimpleName());}
    }
    /** 单进程最多四次网络尝试，所有失败写回持久原意图。 */
    private void publishBounded() {
        for(int count=0;count<4;count++) {
            var lease=outbox.claim();if(lease==null)return;
            ReliableBroker.Outcome outcome;
            try {
                if(!broker.topologyAvailable(ReliableBroker.Destination.TASKS))throw new IOException("TASK_TOPOLOGY_UNVERIFIED");
                var pending=new ReliableBroker.Pending(lease.eventId(),lease.attemptId(),lease.payload(),ReliableBroker.Destination.TASKS);
                outcome=broker.publish(pending,coordinates->outbox.started(lease,coordinates));
            } catch(IOException|TimeoutException invalid) {outcome=new ReliableBroker.Outcome(false,false,null,"TOPOLOGY_UNVERIFIED");}
            outbox.completed(lease,outcome);
            if(!outcome.published())LOG.warn("task message pending eventId={} attemptId={} reason={}",lease.eventId(),lease.attemptId(),outcome.reason());
        }
    }
}
