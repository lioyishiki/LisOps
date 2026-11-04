package io.lisops.controlplane.schedule.service.impl;

import io.lisops.contracts.EntityId;
import io.lisops.controlplane.audit.service.AuditWriter;
import io.lisops.controlplane.identity.service.SecurityAccess;
import io.lisops.controlplane.schedule.dto.ScheduleDtos;
import io.lisops.controlplane.schedule.dto.ScheduleRows;
import io.lisops.controlplane.schedule.repository.ScheduleRepository;
import io.lisops.controlplane.schedule.service.SchedulePlanService;
import io.lisops.controlplane.schedule.validation.QuartzSixFieldValidator;
import io.lisops.controlplane.schedule.validation.ZonedOccurrenceResolver;
import io.lisops.controlplane.task.validation.TaskCommandPolicy;
import io.lisops.controlplane.task.service.TaskIntentService;
import io.lisops.controlplane.task.integration.TaskRecoveryGuard;
import io.lisops.foundation.http.ApiException;
import io.lisops.foundation.security.SecuritySecrets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 协调真实用户、精确版本审批与计划事务，通用执行和恢复规则复用任务用例。 */
@Service
public class SchedulePlanServiceImpl implements SchedulePlanService {
    private final ScheduleRepository plans;
    private final SecurityAccess access;
    private final TaskIntentService tasks;
    private final TaskCommandPolicy commands;
    private final TaskRecoveryGuard recovery;
    private final ZonedOccurrenceResolver occurrences;
    private final AuditWriter audit;
    private final Clock clock;

    /**
     * 注入已有业务合同与时钟；构造注入列出真实事务参与者，不隐藏服务定位器。
     * 构造注入例外于四参数限制：这些是实际事务协作者，禁止仅为缩短参数创建服务定位器；
     * 新增第二类计划用例时重新评估职责拆分。
     */
    public SchedulePlanServiceImpl(ScheduleRepository plans,SecurityAccess access,TaskIntentService tasks,
            TaskCommandPolicy commands,TaskRecoveryGuard recovery,ZonedOccurrenceResolver occurrences,AuditWriter audit,Clock clock) {
        this.plans=plans; this.access=access; this.tasks=tasks; this.commands=commands;
        this.recovery=recovery; this.occurrences=occurrences; this.audit=audit; this.clock=clock;
    }
    /** 查询只在全部主机可见的范围，避免一个授权主机暴露其他主机配置。 */
    @Override @Transactional(readOnly=true)
    public List<ScheduleDtos.Plan> list() {
        access.requireAction("task:read"); return plans.visible(access.visibleHostIds());
    }
    /** 先读取存在性，再核对完整主机集合。 */
    @Override @Transactional(readOnly=true)
    public ScheduleDtos.Plan find(EntityId id) {
        access.requireAction("task:read"); var plan=plans.find(id); access.requireHosts(plan.configuration().hostIds()); return plan;
    }
    /** 首次写入也保存不可变版本；启用必须在独立审批后显式执行。 */
    @Override @Transactional
    public ScheduleDtos.Plan create(ScheduleDtos.PlanWrite request) {
        if (request.version()!=0) throw QuartzSixFieldValidator.invalid("新计划版本必须为零");
        var configuration=validate(request.configuration());
        EntityId owner=access.current().userId(); EntityId id=plans.nextIdentity();
        String generation=recovery.currentGeneration(); tasks.requireOwner(owner,configuration.hostIds(),generation);
        var write=write(new WriteContext(id,owner,configuration,0,generation));
        plans.insert(write); audit.event(owner.toString(),"schedule:create",id.toString(),"SUCCESS");
        recovery.requireCurrent(generation); return plans.find(id);
    }
    /** 事务锁与CAS同时阻止旧租约和并发编辑继续使用旧快照。 */
    @Override @Transactional
    public ScheduleDtos.Plan update(EntityId id,ScheduleDtos.PlanWrite request) {
        var current=owned(id,request.version()); var configuration=validate(request.configuration());
        tasks.requireOwner(current.ownerId(),configuration.hostIds(),current.recoveryGeneration());
        var next=write(new WriteContext(id,current.ownerId(),configuration,current.version()+1,current.recoveryGeneration()));
        plans.update(new ScheduleRows.Write(id,current.ownerId(),next.configuration(),current.version(),
                next.planHash(),next.catalogVersion(),next.commandHash(),next.generation(),next.nextFireAt()));
        audit.event(current.ownerId().toString(),"schedule:update",id.toString(),"SUCCESS");
        recovery.requireCurrent(current.recoveryGeneration()); return plans.find(id);
    }
    /** 启用先做同一解析器预览和精确许可核验，停用立即撤销旧审批及旧租约。 */
    @Override @Transactional
    public ScheduleDtos.Plan enabled(EntityId id,ScheduleDtos.Enable request) {
        var current=owned(id,request.version());
        Instant next=current.nextFireAt();
        if (request.enabled()) {
            var configuration=validate(plans.configuration(current));
            requireCatalog(current,configuration);
            tasks.requireOwner(current.ownerId(),configuration.hostIds(),current.recoveryGeneration());
            next=occurrences.next(configuration,clock.instant());
            if (plans.approval(current,next)==null) throw missingApproval();
        }
        plans.enabled(id,request,next);
        audit.event(current.ownerId().toString(),request.enabled()?"schedule:enable":"schedule:disable",id.toString(),"SUCCESS");
        recovery.requireCurrent(current.recoveryGeneration()); return plans.find(id);
    }
    /** 删除不擅自取消已开始的任务，只失效后续领取和批准。 */
    @Override @Transactional
    public void delete(EntityId id,long version) {
        var current=owned(id,version); plans.delete(id,version);
        audit.event(current.ownerId().toString(),"schedule:delete",id.toString(),"SUCCESS");
        recovery.requireCurrent(current.recoveryGeneration());
    }
    /** 预览没有持久化副作用，也不申请执行许可。 */
    @Override @Transactional(readOnly=true)
    public ScheduleDtos.Preview preview(ScheduleDtos.PreviewRequest request) {
        access.requireAction("task:read"); return occurrences.preview(request,clock.instant());
    }
    /** 审批拒绝自批、内容替换和无限期限，读取当前真实主机权限。 */
    @Override @Transactional
    public ScheduleDtos.Approval approve(EntityId id,ScheduleDtos.ApprovalRequest request) {
        access.requireAction("task:approve"); var current=plans.lock(id);
        var configuration=plans.configuration(current); access.requireHosts(configuration.hostIds());
        EntityId approver=access.current().userId();
        if (approver.equals(current.ownerId())) throw new ApiException("SCHEDULE_SELF_APPROVAL","计划创建人不能自行审批",HttpStatus.FORBIDDEN);
        requireSnapshot(current,request); requireWindow(configuration,request);
        occurrences.requireVersion(configuration);
        requireCatalog(current,configuration);
        recovery.requireCurrent(current.recoveryGeneration());
        tasks.requireOwner(current.ownerId(),configuration.hostIds(),current.recoveryGeneration());
        EntityId approvalId=plans.nextIdentity(); plans.approve(approval(current,request,approvalId,approver));
        audit.event(approver.toString(),"schedule:approve",id+"/"+approvalId,"SUCCESS");
        recovery.requireCurrent(current.recoveryGeneration());
        return plans.approvals(id).stream().filter(saved -> saved.id().equals(approvalId)).findFirst().orElseThrow();
    }
    /** 授权读取不可转移的审批事实。 */
    @Override @Transactional(readOnly=true)
    public List<ScheduleDtos.Approval> approvals(EntityId id) { find(id); return plans.approvals(id); }
    /** 触发历史保留无任务跳过，当前资源权限仍必须满足。 */
    @Override @Transactional(readOnly=true)
    public ScheduleDtos.RunPage runs(EntityId id,int page,int size) { find(id); return plans.runs(id,page,size); }

    /** 统一配置规范化和命令安全性校验，禁止引入任意shell或写命令。 */
    private ScheduleDtos.Configuration validate(ScheduleDtos.Configuration source) {
        access.requireAction("task:create"); access.requireHosts(source.hostIds());
        var command=commands.snapshot(source.commandId(),source.parameters(),source.timeoutSeconds());
        if (!command.readOnly() || !command.safeRetry()) throw QuartzSixFieldValidator.invalid("计划只允许只读且安全重试命令");
        var configuration=new ScheduleDtos.Configuration(source.name().trim(),
                java.util.Collections.unmodifiableSet(new LinkedHashSet<>(source.hostIds().stream().sorted().toList())),
                command.commandId(),command.parameters(),command.timeoutSeconds(),source.cron().trim().toUpperCase(Locale.ROOT).replaceAll("\\s+"," "),
                source.zoneId(),source.tzdbVersion(),source.misfirePolicy(),source.overlapPolicy(),source.approvalPolicy());
        occurrences.preview(new ScheduleDtos.PreviewRequest(configuration.cron(),configuration.zoneId(),configuration.tzdbVersion(),null),clock.instant());
        return configuration;
    }
    /** 后台或其他用户不能借计划维护入口取得owner执行权限。 */
    private ScheduleRows.Plan owned(EntityId id,long version) {
        access.requireAction("task:create"); var current=plans.lock(id);
        access.requireHosts(plans.configuration(current).hostIds());
        if (!access.current().userId().equals(current.ownerId())) throw new ApiException("SCHEDULE_OWNER_REQUIRED","只有创建人可以维护计划",HttpStatus.FORBIDDEN);
        if (current.version()!=version) throw new ApiException("SCHEDULE_VERSION_CONFLICT","计划版本已经变化",HttpStatus.CONFLICT);
        recovery.requireCurrent(current.recoveryGeneration()); return current;
    }
    /** 摘要绑定内容、owner、计划身份、配置版本及原代际，换ID不能借用旧审批。 */
    private ScheduleRows.Write write(WriteContext context) {
        String encoded=plans.encode(context.configuration());
        var command=commands.snapshot(context.configuration().commandId(),context.configuration().parameters(),context.configuration().timeoutSeconds());
        String hash=SecuritySecrets.sha256(context.id()+"\n"+context.owner()+"\n"+context.version()+"\n"+context.generation()
                +"\n"+command.catalogVersion()+"\n"+command.commandHash()+"\n"+encoded);
        return new ScheduleRows.Write(context.id(),context.owner(),encoded,context.version(),hash,command.catalogVersion(),
                command.commandHash(),context.generation(),occurrences.next(context.configuration(),clock.instant()));
    }
    /** 目录升级不能借用旧计划摘要和旧审批。 */
    private void requireCatalog(ScheduleRows.Plan current,ScheduleDtos.Configuration configuration) {
        var command=commands.snapshot(configuration.commandId(),configuration.parameters(),configuration.timeoutSeconds());
        if (current.catalogVersion()!=command.catalogVersion() || !current.commandHash().equals(command.commandHash()))
            throw QuartzSixFieldValidator.invalid("命令目录已经变化，必须修改计划版本并重新审批");
    }
    /** 版本化持久意图的固定上下文。 */
    private record WriteContext(EntityId id,EntityId owner,ScheduleDtos.Configuration configuration,long version,String generation) {}
    /** 外部输入必须与当前精确版本匹配。 */
    private void requireSnapshot(ScheduleRows.Plan current,ScheduleDtos.ApprovalRequest request) {
        if (current.version()!=request.version() || !current.planHash().equals(request.planHash()))
            throw new ApiException("SCHEDULE_APPROVAL_STALE","审批的计划版本或摘要已经变化",HttpStatus.CONFLICT);
    }
    /** UTC窗为左闭右开，到期及24小时边界不允许扩大许可。 */
    private void requireWindow(ScheduleDtos.Configuration configuration,ScheduleDtos.ApprovalRequest request) {
        Instant now=clock.instant();
        if (!request.windowEnd().isAfter(request.windowStart())
                || Duration.between(request.windowStart(),request.windowEnd()).compareTo(Duration.ofHours(24))>0
                || !request.expiresAt().isAfter(now) || !request.expiresAt().isAfter(request.windowStart())
                || request.expiresAt().isAfter(request.windowEnd())) throw QuartzSixFieldValidator.invalid("审批许可窗和有效期必须有限且不超过24小时");
        boolean each=configuration.approvalPolicy()==ScheduleDtos.ApprovalPolicy.EACH_RUN;
        if (each!=(request.scheduledAtUtc()!=null)) throw QuartzSixFieldValidator.invalid("逐次审批必须绑定UTC时刻，窗口审批不填写该字段");
        if (each) requireOccurrence(configuration,request);
    }
    /** 逐次许可不能绑定非Cron时刻，也不能扩展到许可窗以外。 */
    private void requireOccurrence(ScheduleDtos.Configuration configuration,ScheduleDtos.ApprovalRequest request) {
        Instant scheduled=request.scheduledAtUtc();
        if (scheduled.isBefore(request.windowStart()) || !scheduled.isBefore(request.windowEnd())
                || !occurrences.next(configuration,scheduled.minusNanos(1)).equals(scheduled))
            throw QuartzSixFieldValidator.invalid("逐次审批UTC时刻不在许可窗或不符合Cron");
    }
    /** 保存精确批准快照，后续改版只撤销而不覆盖。 */
    private ScheduleRows.Approval approval(ScheduleRows.Plan plan,ScheduleDtos.ApprovalRequest request,EntityId id,EntityId approver) {
        return new ScheduleRows.Approval(id,plan.id(),plan.version(),plan.planHash(),plans.configuration(plan).approvalPolicy().name(),
                approver,plan.recoveryGeneration(),request.windowStart(),request.windowEnd(),request.expiresAt(),request.scheduledAtUtc(),null,null);
    }
    /** 不泄露其他审批或账户信息的固定拒绝。 @return 需要新许可的异常 */
    private ApiException missingApproval() {
        return new ApiException("SCHEDULE_APPROVAL_REQUIRED","启用需要覆盖下次UTC触发的有效独立审批",HttpStatus.CONFLICT);
    }
}
