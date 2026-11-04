package io.lisops.controlplane.task.mapper;

import io.lisops.contracts.EntityId;
import io.lisops.controlplane.task.dto.TaskDtos;
import io.lisops.controlplane.task.dto.TaskRow;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** 保存任务聚合与追加事件，SQL 显式保留行锁、状态版本 CAS 和逻辑关联。 */
@Mapper
public interface TaskMapper {
    /**
     * 查任务。
     * @param id 任务身份
     * @return 未找到时为空
     */
    TaskRow find(@Param("id") EntityId id);
    /**
     * 锁任务。
     * @param id 任务身份
     * @return 未找到时为空
     */
    TaskRow lock(@Param("id") EntityId id);
    /**
     * 查幂等意图。
     * @param owner 创建人
     * @param key 幂等键
     * @return 原任务
     */
    TaskRow idempotent(@Param("owner") EntityId owner, @Param("key") String key);
    /**
     * 插入不可变意图。
     * @param row 任务快照
     * @param key 幂等键
     * @return 插入数
     */
    int insert(@Param("row") TaskRow row, @Param("key") String key);
    /**
     * 版本条件更新可变状态。
     * @param row 原始状态
     * @param changes 已验证变更
     * @return 更新数
     */
    int change(@Param("row") TaskRow row, @Param("changes") Map<String,Object> changes);
    /**
     * 追加生命周期事件。
     * @param event 安全审计事件
     * @return 插入数
     */
    int event(@Param("event") TaskDtos.Event event);
    /**
     * 查追加事件。
     * @param id 任务身份
     * @return 最近五百条
     */
    List<TaskDtos.Event> events(@Param("id") EntityId id);
    /**
     * 授权分页。
     * @param hosts 可见范围
     * @param host 主机过滤
     * @param offset 偏移
     * @param size 数量
     * @return 当前页
     */
    List<TaskRow> page(@Param("hosts") Set<EntityId> hosts, @Param("host") EntityId host,
                      @Param("offset") long offset, @Param("size") int size);
    /**
     * 授权计数。
     * @param hosts 可见范围
     * @param host 主机过滤
     * @return 总数
     */
    long count(@Param("hosts") Set<EntityId> hosts, @Param("host") EntityId host);
    /**
     * 保存独立审批快照。
     * @param facts 服务端审批事实
     * @return 插入数
     */
    int approval(@Param("facts") Map<String,Object> facts);
    /**
     * 保存同事务消息。
     * @param facts 固定消息事实
     * @return 插入数
     */
    int outbox(@Param("facts") Map<String,Object> facts);
    /**
     * 查期限任务。
     * @param now 当前时刻
     * @return 最多一百任务
     */
    List<EntityId> expired(@Param("now") Instant now);
    /**
     * 旧恢复代际的未确认执行需人工核对，不自动重派。
     * @param generation 当前外部权威代际
     * @return 最多一百项
     */
    List<EntityId> staleExecutions(@Param("generation") String generation);
    /**
     * 锁全局预算。
     * @return 单例身份
     */
    int lockDispatchGuard();
    /**
     * 查全局在途。
     * @return 未确认结束的占位数
     */
    int occupied();
    /**
     * 为当前任务占位。
     * @param task 原意图
     * @return 插入数
     */
    int acquireSlot(@Param("task") TaskRow task);
    /**
     * 删除已有可信终止证明的占位。
     * @param id 任务身份
     * @return 删除数
     */
    int releaseSlot(@Param("id") EntityId id);
    /**
     * 验证事件属于原任务。
     * @param event 稳定事件
     * @param task 原任务
     * @return 命中数
     */
    int matchingEvent(@Param("event") EntityId event, @Param("task") EntityId task);
    /**
     * 幂等保存输出。
     * @param id 任务身份
     * @param chunk 输出块
     * @return 插入数
     */
    int appendOutput(@Param("id") EntityId id, @Param("chunk") TaskDtos.OutputChunk chunk);
    /**
     * 查单块用于摘要冲突检查。
     * @param id 任务
     * @param attempt 执行
     * @param sequence 块索引
     * @return 原块
     */
    TaskDtos.OutputChunk outputAt(@Param("id") EntityId id, @Param("attempt") int attempt, @Param("sequence") long sequence);
    /**
     * 有界查输出。
     * @param id 任务
     * @param attempt 执行
     * @param after 游标
     * @param limit 数量
     * @return 输出块
     */
    List<TaskDtos.OutputChunk> output(@Param("id") EntityId id, @Param("attempt") int attempt,
                                     @Param("after") long after, @Param("limit") int limit);
    /**
     * 查询执行结果的完整摘要。
     * @param id 任务
     * @param attempt 执行
     * @return 原摘要或空
     */
    String resultHash(@Param("id") EntityId id,@Param("attempt") int attempt);
    /**
     * 保存完整结果摘要与内容，迟到结果仍可追溯。
     * @param id 任务
     * @param attempt 执行
     * @param hash 完整摘要
     * @param payload 结果JSON
     * @return 插入数
     */
    int saveResult(@Param("id") EntityId id,@Param("attempt") int attempt,@Param("hash") String hash,@Param("payload") String payload);
    /**
     * 执行前读取仍有效的独立审批。
     * @param task 原任务
     * @return 当前独立审批人或空
     */
    EntityId approver(@Param("task") TaskRow task);
}
