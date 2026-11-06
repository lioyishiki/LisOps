package io.lisops.controlplane.task.service.impl;

import io.lisops.contracts.EntityId;
import io.lisops.contracts.task.TaskStatus;
import io.lisops.contracts.task.TaskTransportTypes;
import io.lisops.controlplane.agents.service.TaskAgentAccess;
import io.lisops.controlplane.audit.service.AuditWriter;
import io.lisops.controlplane.task.dto.TaskExecutionPayloads;
import io.lisops.controlplane.task.dto.TaskDtos;
import io.lisops.controlplane.task.dto.TaskRow;
import io.lisops.controlplane.task.repository.TaskRepository;
import io.lisops.controlplane.task.validation.TaskCommandPolicy;
import io.lisops.controlplane.task.service.TaskExecutionService;
import io.lisops.controlplane.task.service.TaskIntentService;
import io.lisops.controlplane.task.service.TaskSourceAuthorization;
import io.lisops.controlplane.task.integration.TaskRecoveryGuard;
import io.lisops.foundation.http.StrictRequestJson;
import io.lisops.foundation.http.ApiException;
import io.lisops.foundation.security.SecuritySecrets;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 管理数据库执行占位和已认证回执；未知执行不会释放占位或伪装成功。 */
@Service
public class TaskExecutionServiceImpl implements TaskExecutionService {
    private final TaskRepository tasks;
    private final TaskRecoveryGuard recovery;
    private final TaskAgentAccess agents;
    private final TaskIntentService intents;
    private final TaskCommandPolicy commands;
    private final StrictRequestJson json;
    private final Clock clock;
    private final TaskSourceAuthorization sources;
    private final AuditWriter audit;
    /**
     * 注入执行事务所需的业务权威，沿用显式构造注入而不引入无职责的参数聚合；拆分执行用例时再收敛依赖。
     *
     * @param tasks 任务持久化及行锁权威
     * @param recovery 当前恢复代际的执行闸门
     * @param agents 已认证探针连接的身份权威
     * @param intents 任务所有者和审批者的授权合同
     * @param commands 允许执行的命令及参数策略
     * @param json 严格载荷解析与验证入口
     * @param clock 执行截止时间使用的统一时钟
     * @param sources 定时任务来源的派发授权合同
     * @param audit 使用独立事务保留拒绝证据的现有审计合同
     */
    public TaskExecutionServiceImpl(TaskRepository tasks,TaskRecoveryGuard recovery,TaskAgentAccess agents,
                                    TaskIntentService intents,TaskCommandPolicy commands,StrictRequestJson json,Clock clock,TaskSourceAuthorization sources,AuditWriter audit) {
        this.tasks=tasks;this.recovery=recovery;this.agents=agents;this.intents=intents;this.commands=commands;this.json=json;this.clock=clock;
        this.sources=sources;
        this.audit=audit;
    }
    /** 在任务行锁及全局预算锁下核验派发权，重投不增加执行序号。 {@inheritDoc} */
    @Override @Transactional public TaskTransportTypes.ClaimResponse claim(TaskTransportTypes.ClaimRequest request) {
        recovery.requireCurrent(request.recoveryGeneration());
        var row=tasks.lock(request.taskId());recovery.requireCurrent(row.recoveryGeneration());
        if(tasks.matchingEvent(request.eventId(),row.id())!=1)throw TaskRepository.conflict();
        if(row.status().terminal())return declined("TERMINAL");
        if(row.status()==TaskStatus.CREATED)return declined("UNAPPROVED");
        if(!clock.instant().isBefore(row.deadline())){expireLocked(row);return declined("TERMINAL");}
        if(row.status()==TaskStatus.RUNNING && !row.cancelRequested())return declined("RUNNING");
        // 已授权的取消必须能在原owner被停用或审批到期后继续终止原进程。
        if(!row.cancelRequested()) {
            intents.requireOwner(row.ownerId(),Set.of(row.hostId()),row.recoveryGeneration());
            if(row.sourcePlanId()==null) {
                var approver=tasks.approver(row);if(approver==null)return declined("APPROVAL_EXPIRED");
                intents.requireApprover(approver,Set.of(row.hostId()),row.recoveryGeneration());
            } else sources.requireDispatch(row);
        }
        var command=commands.snapshot(row.commandId(),tasks.parameters(row),row.timeoutSeconds());
        if(!command.commandHash().equals(row.commandHash()))throw TaskRepository.conflict();
        var route=agents.route(row.hostId(),row.recoveryGeneration());if(route==null)return declined("OFFLINE");
        if(row.status()==TaskStatus.QUEUED) {
            tasks.lockDispatchGuard();
            if(tasks.occupied()>=10||tasks.acquireSlot(row)!=1)return declined("CAPACITY");
            tasks.change(row,Map.of("status",TaskStatus.DISPATCHED,"executionReleased",false,"agentId",route.agentId(),
                    "connectionEpoch",route.connectionEpoch(),"deadline",clock.instant().plusSeconds(row.timeoutSeconds())));
            tasks.event(row.id(),"DISPATCHED","权威占位已提交，等待执行开始确认",null); row=tasks.find(row.id());
        } else if(!route.agentId().equals(row.agentId()))return declined("AGENT_CHANGED");
        recovery.requireCurrent(row.recoveryGeneration());
        List<String> arguments=arguments(command.parameters());
        var dispatch=new TaskTransportTypes.Dispatch(row.id(),row.attempt(),row.hostId(),row.commandId(),1,arguments,row.commandHash(),row.deadline(),row.recoveryGeneration());
        return new TaskTransportTypes.ClaimResponse(true,row.cancelRequested(),dispatch,route.agentId(),route.connectionEpoch(),"READY");
    }
    /** 读取经过命令策略规范化的字符串参数。 */
    private static List<String> arguments(Map<String,Object> parameters) {
        return ((List<?>)parameters.get("args")).stream().map(String.class::cast).toList();
    }
    /** 重新核验当前可信连接后消费严格类型回执。 {@inheritDoc} */
    @Override @Transactional public TaskTransportTypes.ReportResponse report(TaskTransportTypes.Report report) {
        if(report.payload()==null||report.payload().size()>20)throw invalid();
        recovery.requireCurrent(report.recoveryGeneration());
        if(!agents.currentReport(report))throw new ApiException("TASK_AGENT_INVALID","任务回执身份或连接无效",HttpStatus.CONFLICT);
        return switch(report.type()) {
            case "TASK_ACK" -> acknowledge(report,decode(report,TaskExecutionPayloads.Ack.class));
            case "TASK_OUTPUT" -> output(report,decode(report,TaskExecutionPayloads.Output.class));
            case "TASK_RESULT" -> result(report,decode(report,TaskExecutionPayloads.Result.class));
            default -> throw invalid();
        };
    }
    /** 严格解码具体载荷，拒绝额外字段与类型强制转换。 */
    private <T> T decode(TaskTransportTypes.Report report,Class<T> type) {return json.read(tasks.encode(report.payload()).getBytes(StandardCharsets.UTF_8),type);}
    /** 在任务行锁下核对执行身份，连接重建可以重放同一账本但不能换Agent或attempt。 */
    private TaskRow execution(TaskTransportTypes.Report report,EntityId id,int attempt,String hash) {
        var row=tasks.lock(id);recovery.requireCurrent(row.recoveryGeneration());
        if(!row.hostId().equals(report.hostId())||!report.agentId().equals(row.agentId())||row.attempt()!=attempt
                ||!row.commandHash().equals(hash)||row.connectionEpoch()==null||report.connectionEpoch()<row.connectionEpoch())throw TaskRepository.conflict();
        return row;
    }
    /** 执行开始与消息确认分开，STARTED才进入RUNNING。 */
    private TaskTransportTypes.ReportResponse acknowledge(TaskTransportTypes.Report report,TaskExecutionPayloads.Ack ack) {
        var row=execution(report,ack.taskId(),ack.attempt(),ack.commandHash());
        if(row.status().terminal())return received("LATE_ACK");
        if("STARTED".equals(ack.status())) {
            if(ack.pid()==null||ack.pid()<=0||ack.startedAt()==null)throw invalid();
            if(row.status()==TaskStatus.DISPATCHED){tasks.change(row,Map.of("status",TaskStatus.RUNNING,"startedAt",ack.startedAt()));tasks.event(row.id(),"STARTED","Agent已确认执行开始",null);}
        } else {
            // REJECTED不证明同attempt从未启动；账本未知或取消拒绝不能释放真实在途占位。
            if(!row.requiresManualReview())tasks.change(row,Map.of("requiresManualReview",true,"reviewReason",safeReason(ack.reason())));
            tasks.event(row.id(),"EXECUTION_REJECTED",safeReason(ack.reason()),null);
        }
        recovery.requireCurrent(row.recoveryGeneration());return received("PERSISTED");
    }
    /** 幂等输出索引必须保持内容相同，两输出流共享总预算。 */
    private TaskTransportTypes.ReportResponse output(TaskTransportTypes.Report report,TaskExecutionPayloads.Output output) {
        var row=execution(report,output.taskId(),output.attempt(),output.commandHash());
        int bytes=output.text().getBytes(StandardCharsets.UTF_8).length;if(bytes>16384)throw invalid();
        var chunk=new TaskDtos.OutputChunk(output.attempt(),output.index(),output.stream(),output.text(),false);
        var existing=tasks.outputAt(row.id(),row.attempt(),output.index());
        if(existing!=null){if(!existing.equals(chunk))throw TaskRepository.conflict();return received("DUPLICATE");}
        if(row.outputHash()!=null)throw TaskRepository.conflict();
        if(row.outputBytes()+bytes>1048576)throw invalid();
        tasks.appendOutput(row.id(),chunk);tasks.change(row,Map.of("outputBytes",row.outputBytes()+bytes));
        recovery.requireCurrent(row.recoveryGeneration());return received("PERSISTED");
    }
    /** 输出齐全并验证摘要后保存最终结果；迟到结果只追加证据，不反转终态。 */
    private TaskTransportTypes.ReportResponse result(TaskTransportTypes.Report report,TaskExecutionPayloads.Result result) {
        var row=execution(report,result.taskId(),result.attempt(),result.commandHash());
        if(!result.status().terminal())throw invalid();
        if(result.status()==TaskStatus.SUCCEEDED&&(result.requiresManualReview()||result.exitCode()==null||result.exitCode()!=0))throw invalid();
        if(!outputMatches(row,result))return new TaskTransportTypes.ReportResponse(false,null,"OUTPUT_INCOMPLETE");
        if(row.outputHash()!=null) {
            String digest=SecuritySecrets.sha256(tasks.encode(result));
            if(!row.outputHash().equals(result.outputHash())||!digest.equals(tasks.resultHash(row.id(),row.attempt()))) {
                // 拒绝会回滚当前任务事务，必须通过独立审计事务保留证据；仅记录可信标识，不保存载荷正文。
                audit.denied("agent:"+report.agentId(),"task:result:conflict","task:"+row.id()+"/attempt:"+row.attempt(),"DENIED");
                throw TaskRepository.conflict();
            }
            return finalAck(row,result.outputHash());
        }
        if(row.status()==TaskStatus.DISPATCHED&&result.status()==TaskStatus.SUCCEEDED) {
            tasks.change(row,Map.of("status",TaskStatus.RUNNING));row=tasks.find(row.id());
        }
        var changes=resultChanges(row,result);
        tasks.saveResult(row.id(),row.attempt(),SecuritySecrets.sha256(tasks.encode(result)),tasks.encode(result));
        tasks.change(row,changes);
        if(!result.requiresManualReview())tasks.releaseSlot(row.id());
        if(row.requiresManualReview()&&!result.requiresManualReview())
            tasks.event(row.id(),"TERMINATION_CONFIRMED","已取得同一执行的可信终止，解除当前未知标志；原超时、拒绝及人工复核事件保留",null);
        tasks.event(row.id(),row.status().terminal()?"LATE_RESULT":"RESULT",safeReason(result.reason()),null);
        recovery.requireCurrent(row.recoveryGeneration());return finalAck(row,result.outputHash());
    }
    /** 持久输出必须连续、字节数与摘要完全一致。 */
    private boolean outputMatches(TaskRow row,TaskExecutionPayloads.Result result) {
        var chunks=tasks.output(row.id(),row.attempt(),-1,1024);
        if(chunks.size()!=result.outputChunks())return false;
        StringBuilder combined=new StringBuilder();
        for(int index=0;index<chunks.size();index++){if(chunks.get(index).sequence()!=index)return false;combined.append(chunks.get(index).text());}
        String text=combined.toString();return text.getBytes(StandardCharsets.UTF_8).length==result.outputBytes()
                &&SecuritySecrets.sha256(text).equals(result.outputHash());
    }
    /** 构建终态变更；UNKNOWN账本失败不能被当成可信终止。 */
    private Map<String,Object> resultChanges(TaskRow row,TaskExecutionPayloads.Result result) {
        var changes=new HashMap<String,Object>();changes.put("outputHash",result.outputHash());changes.put("truncated",result.truncated());
        changes.put("finishedAt",result.finishedAt());
        if(!row.status().terminal()) {
            changes.put("status",result.status());
        }
        if(result.requiresManualReview()){changes.put("requiresManualReview",true);changes.put("reviewReason",safeReason(result.reason()));}
        else {
            changes.put("executionReleased",true);
            // 只有首次完整可信最终结果能解除当前未知；已持久UNKNOWN结果在上方摘要分支不可被覆盖。
            if(row.requiresManualReview()) {
                changes.put("requiresManualReview",false);changes.put("reviewReason",null);
            }
        }
        return changes;
    }
    /** 截止任务保留未知执行占位，禁止假定超时即未发生执行。 {@inheritDoc} */
    @Override @Transactional public void expire(EntityId taskId) {
        var row=tasks.lock(taskId);if(!row.status().terminal()&&!clock.instant().isBefore(row.deadline()))expireLocked(row);
    }
    /** 截止后的派发或运行结果未知必须保留占位，直到收到可信终止。 */
    private void expireLocked(TaskRow row) {
        recovery.requireCurrent(row.recoveryGeneration());boolean unknown=row.status()==TaskStatus.DISPATCHED||row.status()==TaskStatus.RUNNING;
        var changes=new HashMap<String,Object>();changes.put("status",TaskStatus.TIMED_OUT);
        if(unknown){changes.put("requiresManualReview",true);changes.put("reviewReason","执行截止，尚未取得可信终止结果");}
        tasks.change(row,changes);tasks.event(row.id(),"TIMED_OUT",unknown?"执行效果未知，等待人工复核":"确认未派发的排队或审批超时",null);
    }
    /** 固定派发延后原因。 */
    private static TaskTransportTypes.ClaimResponse declined(String reason) {return new TaskTransportTypes.ClaimResponse(false,false,null,null,null,reason);}
    /** 普通持久接收确认不代表执行成功。 */
    private static TaskTransportTypes.ReportResponse received(String reason) {return new TaskTransportTypes.ReportResponse(true,null,reason);}
    /** 返回可让Agent清理输出的完整摘要确认。 */
    private static TaskTransportTypes.ReportResponse finalAck(TaskRow row,String outputHash) {
        return new TaskTransportTypes.ReportResponse(true,new TaskTransportTypes.ResultAck(row.id(),row.attempt(),row.commandHash(),outputHash),"PERSISTED");
    }
    /** 原因只接收有限标识符，不把Agent任意正文写入审计。 */
    private static String safeReason(String reason) {return reason!=null&&reason.matches("[A-Z0-9_:-]{1,128}")?reason:"AGENT_RESULT";}
    /** 固定载荷拒绝。 */
    private static ApiException invalid() {return new ApiException("TASK_REPORT_INVALID","任务回执不符合执行合同",HttpStatus.BAD_REQUEST);}
}
