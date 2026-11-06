package io.lisops.taskworker.execution.mapper;

import io.lisops.taskworker.execution.dto.InboxLease;
import java.util.List;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/** 使用 MyBatis 参数绑定和 PG 租约，保证多工人竞争与迟到回执安全。 */
@Mapper
public interface TaskInboxMapper {
    /** 首次消息落库；同事件不同内容不能覆盖。 @param eventId 稳定事件主键 @param taskId 任务主键 @param generation 恢复代际 @return 新增行数 */
    @Insert("INSERT INTO task_worker_inbox(event_id,task_id,recovery_generation) VALUES(#{eventId},#{taskId},#{generation}) ON CONFLICT(event_id) DO NOTHING")
    int insert(@Param("eventId") long eventId, @Param("taskId") long taskId, @Param("generation") String generation);

    /** 验证重复消息仍然指向同一任务及代际。 @param eventId 稳定事件主键 @param taskId 任务主键 @param generation 恢复代际 @return 完全相同的记录数 */
    @Select("SELECT count(*) FROM task_worker_inbox WHERE event_id=#{eventId} AND task_id=#{taskId} AND recovery_generation=#{generation}")
    int matching(@Param("eventId") long eventId, @Param("taskId") long taskId, @Param("generation") String generation);

    /** 每轮最多两项，三秒双跳网络预算低于三十秒租约。 @param owner 当前进程身份 @return 最多两条当前租约 */
    @Select("""
            WITH due AS (SELECT event_id FROM task_worker_inbox
              WHERE status='PENDING' AND next_attempt_at<=CURRENT_TIMESTAMP
                AND (lease_until IS NULL OR lease_until<CURRENT_TIMESTAMP)
              ORDER BY next_attempt_at,event_id FOR UPDATE SKIP LOCKED LIMIT 2)
            UPDATE task_worker_inbox i SET lease_owner=#{owner},lease_version=i.lease_version+1,
              lease_until=CURRENT_TIMESTAMP+INTERVAL '30 seconds'
            FROM due WHERE i.event_id=due.event_id
            RETURNING i.event_id AS "eventId",i.task_id AS "taskId",i.recovery_generation AS "recoveryGeneration",
              i.lease_version AS "leaseVersion",i.failure_count AS "failureCount"
            """)
    List<InboxLease> claim(@Param("owner") String owner);

    /** 仅当前未过期租约可结束或延后；网络调用不占数据库事务。 @param lease 当前租约 @param owner 当前进程身份 @param update 完成决定 @return 条件更新行数 */
    @Update("""
            UPDATE task_worker_inbox SET status=#{update.status},failure_count=#{update.failures},last_reason=#{update.reason},
              next_attempt_at=CURRENT_TIMESTAMP+make_interval(secs=>#{update.delaySeconds}),lease_until=NULL,lease_owner=NULL,
              completed_at=CASE WHEN #{update.status}='PENDING' THEN NULL ELSE CURRENT_TIMESTAMP END
            WHERE event_id=#{lease.eventId} AND lease_owner=#{owner} AND lease_version=#{lease.leaseVersion}
              AND lease_until>CURRENT_TIMESTAMP AND status='PENDING'
            """)
    int finish(@Param("lease") InboxLease lease, @Param("owner") String owner, @Param("update") Decision update);

    /** 参数化更新决定，不允许远端正文进入审计原因。 */
    record Decision(String status, int failures, String reason, int delaySeconds) {}
}
