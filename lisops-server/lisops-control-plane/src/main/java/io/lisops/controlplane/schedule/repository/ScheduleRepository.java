package io.lisops.controlplane.schedule.repository;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.lisops.contracts.EntityId;
import io.lisops.controlplane.schedule.dto.ScheduleDtos;
import io.lisops.controlplane.schedule.dto.ScheduleRows;
import io.lisops.controlplane.schedule.mapper.ScheduleMapper;
import io.lisops.foundation.http.ApiException;
import io.lisops.foundation.persistence.id.SnowflakeIds;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Repository;

/** 统一计划JSON、雪花身份和PG条件写，不持有第二套事务或数据库连接。 */
@Repository
public class ScheduleRepository {
    private final ScheduleMapper mapper;
    private final ObjectMapper json;
    private final SnowflakeIds ids;

    /** 注入当前事务映射、已有JSON和官方雪花供号。 */
    public ScheduleRepository(ScheduleMapper mapper,ObjectMapper json,SnowflakeIds ids) {
        this.mapper=mapper; this.json=json; this.ids=ids;
    }
    /** 新实体统一使用官方协调雪花ID。 @return 正BIGINT身份 */
    public EntityId nextIdentity() { return new EntityId(ids.generate()); }
    /** 不同JVM版本不能混用调度集群；版本升级必须先完成显式迁移和计划重新审批。 */
    public void requireClusterTzdb(String version) {
        mapper.installTzdb(version);
        if (!version.equals(mapper.clusterTzdb())) throw new ApiException("SCHEDULE_CLUSTER_TZDB_MISMATCH","当前JVM的tzdb版本与调度集群不一致",HttpStatus.CONFLICT);
    }
    /** 查询完整覆盖授权主机的计划。 @param hosts 可见主机 @return 有界计划列表 */
    public List<ScheduleDtos.Plan> visible(Set<EntityId> hosts) {
        return hosts.isEmpty()?List.of():mapper.visible(hosts).stream().map(this::plan).toList();
    }
    /** 查找可解释旧触发的计划。 @param id 计划身份 @return 当前或已删除计划 */
    public ScheduleDtos.Plan find(EntityId id) { return plan(require(mapper.find(id))); }
    /** 锁定有效计划，改版和调度互斥。 @param id 计划身份 @return 当前数据库行 */
    public ScheduleRows.Plan lock(EntityId id) { return require(mapper.lock(id)); }
    /** 持久行转换为公开配置。 @param row 真实持久行 @return 计划视图 */
    public ScheduleDtos.Plan plan(ScheduleRows.Plan row) {
        return new ScheduleDtos.Plan(row.id(),row.ownerId(),configuration(row),row.version(),row.planHash(),row.catalogVersion(),row.commandHash(),
                row.recoveryGeneration(),row.enabled(),row.nextFireAt(),row.blockedReason(),row.createdAt(),row.updatedAt());
    }
    /** 解码内部固定快照，存储损坏必须明确失败。 @param row 真实持久行 @return 不可变配置 */
    public ScheduleDtos.Configuration configuration(ScheduleRows.Plan row) {
        try { return json.readValue(row.configuration(),ScheduleDtos.Configuration.class); }
        catch (JsonProcessingException failure) { throw new IllegalStateException("计划持久配置无法解码",failure); }
    }
    /** 规范编码服务端已验证的配置。 @param configuration 固定配置 @return JSON文本 */
    public String encode(ScheduleDtos.Configuration configuration) {
        try { return json.writeValueAsString(configuration); }
        catch (JsonProcessingException failure) { throw new IllegalStateException("计划配置无法编码",failure); }
    }
    /** 新建和版本快照参与同一事务。 @param write 固定持久命令 */
    public void insert(ScheduleRows.Write write) { mapper.insert(write); mapper.revision(write); }
    /** CAS改版后撤销全部旧审批，历史版本不覆盖。 @param write 固定持久命令 */
    public void update(ScheduleRows.Write write) {
        changed(mapper.update(write)); mapper.revoke(write.id()); mapper.revision(write);
    }
    /** 启停失效租约，停用同时撤销审批。 @param id 计划身份 @param request 目标状态 */
    public void enabled(EntityId id,ScheduleDtos.Enable request,Instant next) {
        changed(mapper.enabled(id,request,next));
        if (!request.enabled()) mapper.revoke(id);
    }
    /** 逻辑删除保留正在执行的任务与历史。 @param id 计划身份 @param version 当前版本 */
    public void delete(EntityId id,long version) { changed(mapper.delete(id,version)); mapper.revoke(id); }
    /** 保存有限批准，不更新任何执行状态。 @param approval 固定审批快照 */
    public void approve(ScheduleRows.Approval approval) { mapper.approve(approval); }
    /** 返回审批的历史和撤销事实。 @param id 计划身份 @return 有界审批列表 */
    public List<ScheduleDtos.Approval> approvals(EntityId id) {
        return mapper.approvals(id).stream().map(approval -> new ScheduleDtos.Approval(approval.id(),approval.planVersion(),
                approval.planHash(),ScheduleDtos.ApprovalPolicy.valueOf(approval.policy()),approval.approvedBy(),
                approval.windowStart(),approval.windowEnd(),approval.expiresAt(),approval.scheduledAtUtc(),
                approval.consumedAt(),approval.revokedAt())).toList();
    }
    /** 事务锁住真正有效的批准。 @param plan 精确版本 @param scheduled 原始UTC触发 @return 有效批准或null */
    public ScheduleRows.Approval approval(ScheduleRows.Plan plan,Instant scheduled) { return mapper.approval(plan,scheduled); }
    /** 逐次审批最多消耗一次。 @param approval 锁住的批准 */
    public void consume(ScheduleRows.Approval approval) {
        if (approval.policy().equals(ScheduleDtos.ApprovalPolicy.EACH_RUN.name())) changed(mapper.consume(approval.id()));
    }
    /** 原子领取的上界固定为一百，租约由数据库时钟计算。 @param claim 领取上下文 @return 带新栅栏的计划 */
    public List<ScheduleRows.Plan> claim(ScheduleRows.Claim claim) {
        if (claim.limit()<1 || claim.limit()>100) throw new IllegalArgumentException("计划领取批次必须为1至100");
        return mapper.claim(claim);
    }
    /** 核验租约持有人、代际和版本。 @param lease 原领取栅栏 @return 有效行或null */
    public ScheduleRows.Plan lockLease(ScheduleRows.Lease lease) { return mapper.lockLease(lease); }
    /** 水位必须与裁决一起提交，旧租约会使整个事务回滚。 */
    public void advance(ScheduleRows.Lease lease,Instant next,String reason) { changed(mapper.advance(lease,next,reason)); }
    /** 只隔离旧代际，不给旧计划或审批换代。 @param generation 当前外部可信代际 */
    public void isolate(String generation) { mapper.isolate(generation); }
    /** 解析或目录失效必须可见且停止热循环，不改变原配置版本。 */
    public void quarantine(ScheduleRows.Lease lease,String reason) { changed(mapper.quarantine(lease,reason)); }
    /** 有界扫描已终止任务的活动占位。 @param generation 当前可信代际 @return 锁住的占位 */
    public List<ScheduleRows.Active> activeBatch(String generation) { return mapper.activeBatch(generation); }
    /** 唯一触发写入成功才允许创建实际任务。 @param run 固定触发事实 @return 是否第一次裁决 */
    public boolean run(ScheduleRows.Run run) { return mapper.run(run)==1; }
    /** 关联同事务已经创建的任务。 @param runId 唯一触发 @param taskId 原任务身份 */
    public void attachTask(EntityId runId,EntityId taskId,EntityId approvalId) { changed(mapper.attachTask(runId,taskId,approvalId)); }
    /** 读取原任务绑定的不可变触发；未命中返回null，由授权用例拒绝。 */
    public ScheduleRows.Run findRun(EntityId id) { return mapper.findRun(id); }
    /** 读取该触发消耗的原审批，而不是临时挑选一个新审批代替。 */
    public ScheduleRows.Approval approvalForRun(EntityId id) { return mapper.approvalForRun(id); }
    /** 活动占位不能覆盖另一个未知执行。 @param active 唯一占位 */
    public void reserve(ScheduleRows.Active active) { changed(mapper.reserve(active)); }
    /** 读取并锁住活动占位。 @param planId 计划 @param hostId 主机 @return 当前占位或null */
    public ScheduleRows.Active active(EntityId planId,EntityId hostId) { return mapper.active(planId,hostId); }
    /** 按原run和task条件释放，重复证明幂等。 @param active 原占位 */
    public void release(ScheduleRows.Active active) { mapper.release(active); }
    /** 分页读取原始时刻和实际决策。 @param id 计划 @param page 页码 @param size 每页上限 @return 触发历史 */
    public ScheduleDtos.RunPage runs(EntityId id,int page,int size) {
        List<ScheduleDtos.Run> runs=mapper.runs(id,(page-1)*size,size).stream().map(run -> new ScheduleDtos.Run(run.id(),
                run.planId(),run.planVersion(),run.hostId(),run.scheduledAtUtc(),run.actualAt(),
                ScheduleDtos.RunOutcome.valueOf(run.outcome()),run.reason(),run.taskId(),run.skippedCount(),
                run.planHash(),run.recoveryGeneration())).toList();
        return new ScheduleDtos.RunPage(runs,mapper.countRuns(id),page,size);
    }
    /** 统一缺失计划语义。 @param row 查询结果 @return 确认存在的行 */
    private ScheduleRows.Plan require(ScheduleRows.Plan row) {
        if (row==null) throw new ApiException("SCHEDULE_NOT_FOUND","巡检计划不存在",HttpStatus.NOT_FOUND);
        return row;
    }
    /** 条件写失败绝不继续提交任务。 @param affected 实际受影响行数 */
    private void changed(int affected) {
        if (affected!=1) throw new ApiException("SCHEDULE_VERSION_CONFLICT","计划版本、租约或审批已经变化",HttpStatus.CONFLICT);
    }
}
