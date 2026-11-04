package io.lisops.controlplane.task.repository;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.lisops.contracts.EntityId;
import io.lisops.contracts.task.TaskStatus;
import io.lisops.controlplane.task.dto.TaskDtos;
import io.lisops.controlplane.task.dto.TaskRow;
import io.lisops.controlplane.task.mapper.TaskMapper;
import io.lisops.controlplane.task.validation.TaskTransitionPolicy;
import io.lisops.foundation.http.ApiException;
import io.lisops.foundation.persistence.id.SnowflakeIds;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.time.Instant;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Repository;

/** 统一任务持久化、参数编码与状态 CAS，业务服务不直接操作 SQL。 */
@Repository
public class TaskRepository {
    private final TaskMapper mapper;
    private final ObjectMapper json;
    private final SnowflakeIds ids;
    private final Clock clock;
    /**
     * 注入持久化边界。
     * @param mapper SQL映射
     * @param json 固定参数编码
     * @param ids 雪花发号
     * @param clock UTC时钟
     */
    public TaskRepository(TaskMapper mapper, ObjectMapper json, SnowflakeIds ids, Clock clock) {
        this.mapper=mapper; this.json=json; this.ids=ids; this.clock=clock;
    }
    /**
     * 获取任务，未命中明确404。
     * @param id 任务身份
     * @return 当前快照
     */
    public TaskRow find(EntityId id) { return require(mapper.find(id)); }
    /**
     * 锁任务，锁保持到外层事务结束。
     * @param id 任务身份
     * @return 当前快照
     */
    public TaskRow lock(EntityId id) { return require(mapper.lock(id)); }
    /**
     * 发号保持全仓统一实现。
     * @return 新雪花身份
     */
    public EntityId nextId() { return new EntityId(ids.generate()); }
    /**
     * 获取原幂等意图。
     * @param owner 创建人
     * @param key 幂等键
     * @return 原任务或空
     */
    public TaskRow idempotent(EntityId owner,String key) { return mapper.idempotent(owner,key); }
    /**
     * 插入一次意图。
     * @param task 快照
     * @param key 幂等键
     * @return 是否新插入
     */
    public boolean insert(TaskRow task,String key) { return mapper.insert(task,key)==1; }
    /**
     * 根据版本更新并可选验证状态边。
     * @param task 原快照
     * @param changes 固定变更
     */
    public void change(TaskRow task, Map<String,Object> changes) {
        if (changes.containsKey("status")) TaskTransitionPolicy.require(task.status(),(TaskStatus) changes.get("status"));
        if (mapper.change(task,changes)!=1) throw conflict();
    }
    /**
     * 追加安全事件，用户文本先去除换行与常见密钥。
     * @param task 任务
     * @param type 固定事件
     * @param reason 说明
     * @param actor 主体
     */
    public void event(EntityId task,String type,String reason,EntityId actor) {
        mapper.event(new TaskDtos.Event(nextId(),task,type,safeText(reason),actor,clock.instant()));
    }
    /**
     * 审批与消费在同一事务记录，不给客户端写入hash。
     * @param task 任务
     * @param approver 独立审批人
     */
    public void approve(TaskRow task,EntityId approver) {
        mapper.approval(Map.of("id",nextId(),"taskId",task.id(),"approverId",approver,"commandHash",task.commandHash(),
                "version",task.version(),"generation",task.recoveryGeneration(),"expiresAt",task.deadline(),"now",clock.instant()));
    }
    /**
     * 稳定消息ID属于业务意图，每次网络发布另用attempt身份。
     * @param task 原意图
     * @param type EXECUTE或CANCEL
     */
    public void enqueue(TaskRow task,String type) {
        EntityId event=nextId();
        String payload=encode(Map.of("eventId",event.toString(),"taskId",task.id().toString(),"recoveryGeneration",task.recoveryGeneration()));
        mapper.outbox(Map.of("eventId",event,"taskId",task.id(),"type",type,"payload",payload,"generation",task.recoveryGeneration()));
    }
    /**
     * 查询授权范围内的有界任务页。
     * @param hosts 主机范围
     * @param host 过滤
     * @param page 页码
     * @param size 大小
     * @return 当前页
     */
    public TaskDtos.Page<TaskDtos.TaskView> page(Set<EntityId> hosts,EntityId host,int page,int size) {
        var rows=mapper.page(hosts,host,(page-1L)*size,size);
        return new TaskDtos.Page<>(rows.stream().map(this::view).toList(),mapper.count(hosts,host),page,size);
    }
    /**
     * 返回追加事件。
     * @param id 任务
     * @return 有界事件
     */
    public List<TaskDtos.Event> events(EntityId id) {return mapper.events(id);}
    /**
     * 返回某次执行的有界输出。
     * @param id 任务
     * @param attempt 执行
     * @param after 游标
     * @param limit 上限
     * @return 输出块
     */
    public List<TaskDtos.OutputChunk> output(EntityId id,int attempt,long after,int limit) {return mapper.output(id,attempt,after,limit);}
    /**
     * 查询幂等输出块。
     * @param id 任务
     * @param attempt 执行
     * @param sequence 索引
     * @return 原块或空
     */
    public TaskDtos.OutputChunk outputAt(EntityId id,int attempt,long sequence) {return mapper.outputAt(id,attempt,sequence);}
    /**
     * 插入原输出块。
     * @param id 任务
     * @param chunk 已验证块
     * @return 是否新插入
     */
    public int appendOutput(EntityId id,TaskDtos.OutputChunk chunk) {return mapper.appendOutput(id,chunk);}
    /**
     * 查询到期任务。
     * @param now 当前时间
     * @return 最多一百项
     */
    public List<EntityId> expired(Instant now) {return mapper.expired(now);}
    /**
     * 查旧代际未确认执行。
     * @param generation 当前权威代际
     * @return 需隔离核对的任务
     */
    public List<EntityId> staleExecutions(String generation) {return mapper.staleExecutions(generation);}
    /**
     * 复核事件逻辑归属。
     * @param event 事件
     * @param task 任务
     * @return 命中数
     */
    public int matchingEvent(EntityId event,EntityId task) {return mapper.matchingEvent(event,task);}
    /** 锁全局执行预算，调用者已有事务。 */
    public void lockDispatchGuard() {mapper.lockDispatchGuard();}
    /**
     * 查询未确认终止的全局占位。
     * @return 占位数
     */
    public int occupied() {return mapper.occupied();}
    /**
     * 在唯一主机约束下占位。
     * @param task 当前任务
     * @return 插入数
     */
    public int acquireSlot(TaskRow task) {return mapper.acquireSlot(task);}
    /**
     * 仅在可信终止路径释放。
     * @param id 任务
     * @return 删除数
     */
    public int releaseSlot(EntityId id) {return mapper.releaseSlot(id);}
    /**
     * 查询完整结果摘要。
     * @param id 任务
     * @param attempt 执行
     * @return 原摘要
     */
    public String resultHash(EntityId id,int attempt) {return mapper.resultHash(id,attempt);}
    /**
     * 保存不可变完整结果。
     * @param id 任务
     * @param attempt 执行
     * @param hash 摘要
     * @param payload 固定JSON
     * @return 插入数
     */
    public int saveResult(EntityId id,int attempt,String hash,String payload) {return mapper.saveResult(id,attempt,hash,payload);}
    /**
     * 查仍有效的原独立审批人。
     * @param task 任务快照
     * @return 审批人或空
     */
    public EntityId approver(TaskRow task) {return mapper.approver(task);}
    /**
     * 转公开视图，隐藏内部连接信息。
     * @param row 持久快照
     * @return API视图
     */
    public TaskDtos.TaskView view(TaskRow row) {
        return new TaskDtos.TaskView(row.id(),row.hostId(),row.ownerId(),row.commandId(),parameters(row),row.status(),row.attempt(),
                row.version(),row.timeoutSeconds(),row.commandHash(),row.recoveryGeneration(),row.deadline(),row.requiresManualReview(),
                row.reviewReason(),row.cancelRequested(),row.executionReleased(),row.createdAt(),row.updatedAt(),row.sourcePlanId(),
                row.sourcePlanVersion(),row.sourceRunId(),row.scheduledAtUtc(),row.truncated(),row.outputBytes(),
                row.retryOfTaskId(),row.retryOfAttempt());
    }
    /**
     * 固定参数JSON仅在可信持久化边界解析。
     * @param row 原快照
     * @return 已存参数
     */
    public Map<String,Object> parameters(TaskRow row) {
        try { return json.readValue(row.parameters(),new TypeReference<>() {}); }
        catch (JsonProcessingException corrupt) { throw new IllegalStateException("任务参数持久化内容损坏",corrupt); }
    }
    /**
     * 编码已有严格合同内容。
     * @param content 规范内容
     * @return JSON
     */
    public String encode(Object content) {
        try { return json.writeValueAsString(content); }
        catch (JsonProcessingException invalid) { throw new IllegalStateException("任务合同编码失败",invalid); }
    }
    /**
     * 固定文本预算与脱敏规则，禁止自由换行进入审计。
     * @param reason 原说明
     * @return 安全文本
     */
    private static String safeText(String reason) {
        String safe=reason.replaceAll("[\\r\\n\\p{Cntrl}]"," ")
                .replaceAll("(?i)(password|token|secret|api[_-]?key)\\s*[=:]\\s*[^\\s,;]+","$1=[REDACTED]");
        return safe.substring(0,Math.min(1024,safe.length()));
    }
    /**
     * 拒绝不存在的任务。
     * @param row 查询快照
     * @return 存在的任务
     */
    private static TaskRow require(TaskRow row) {
        if(row==null) throw new ApiException("TASK_NOT_FOUND","任务不存在",HttpStatus.NOT_FOUND);
        return row;
    }
    /**
     * 统一并发与快照冲突。
     * @return 冲突异常
     */
    public static ApiException conflict() { return new ApiException("TASK_VERSION_CONFLICT","任务状态或版本已经变化",HttpStatus.CONFLICT); }
}
