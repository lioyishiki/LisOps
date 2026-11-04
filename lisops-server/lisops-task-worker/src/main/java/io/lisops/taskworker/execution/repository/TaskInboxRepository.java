package io.lisops.taskworker.execution.repository;

import io.lisops.contracts.task.TaskTransportTypes.ClaimRequest;
import io.lisops.taskworker.execution.dto.InboxLease;
import io.lisops.taskworker.execution.mapper.TaskInboxMapper;
import java.util.List;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.support.TransactionTemplate;

/** 封装收件箱提交与租约访问，消费者只能在提交返回后确认消息。 */
@Repository
public final class TaskInboxRepository {
    private final TaskInboxMapper mapper;
    private final TransactionTemplate transactions;

    /** 注入 MyBatis 映射和官方事务模板。 @param mapper 收件箱映射 @param transactionManager 官方事务管理器 */
    public TaskInboxRepository(TaskInboxMapper mapper, org.springframework.transaction.PlatformTransactionManager transactionManager) {
        this.mapper = mapper; this.transactions = new TransactionTemplate(transactionManager);
    }

    /** 原子持久化并核对消息身份，重复合法消费不会产生第二个执行意图。 @param event 严格校验的事件 */
    public void receive(ClaimRequest event) {
        transactions.executeWithoutResult(transaction -> {
            mapper.insert(event.eventId().value(), event.taskId().value(), event.recoveryGeneration());
            if (mapper.matching(event.eventId().value(), event.taskId().value(), event.recoveryGeneration()) != 1)
                throw new IllegalArgumentException("TASK_EVENT_IDENTITY_CONFLICT");
        });
    }
    /** 领取有界当前租约。 @param owner 当前进程身份 @return 最多两条租约 */
    public List<InboxLease> claim(String owner) { return transactions.execute(transaction -> mapper.claim(owner)); }
    /** 按栅栏结束或延后记录。 @param lease 当前租约 @param owner 当前进程身份 @param decision 持久决定 */
    public void finish(InboxLease lease, String owner, TaskInboxMapper.Decision decision) { mapper.finish(lease, owner, decision); }
}
