package io.lisops.controlplane.evidence.service.impl;

import io.lisops.contracts.EntityId;
import io.lisops.controlplane.evidence.dto.EvidenceTypes;
import io.lisops.controlplane.evidence.service.DiagnosticQueryService;
import io.lisops.controlplane.evidence.service.EvidenceService;
import io.lisops.foundation.http.ApiException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/** 按固定只读工具类型编排实际来源，平台来源与OS采集分别遵守同一归档授权边界。 */
@Service("diagnosticQueryService")
public class DiagnosticQueryServiceImpl implements DiagnosticQueryService {
    private final DiagnosticEvidenceFreezer freezer;
    private final EvidenceService evidence;
    private final DiagnosticPlatformSource platform;
    private final DiagnosticMetricSource metrics;

    /**
     * 注入冻结、OS采集、平台和VM实际来源。
     * @param freezer 当前权限与不可变引用
     * @param evidence 可信OS证据采集
     * @param platform 资产和变更事实
     * @param metrics VM唯一指标事实
     */
    public DiagnosticQueryServiceImpl(DiagnosticEvidenceFreezer freezer,EvidenceService evidence,DiagnosticPlatformSource platform,DiagnosticMetricSource metrics) {
        this.freezer=freezer; this.evidence=evidence; this.platform=platform; this.metrics=metrics;
    }

    /**
     * 来源不可用不能伪造成空的健康数据；任务执行尚未实现时明确返回能力不足。
     * @param hostId 当前授权主机
     * @param query 固定类型参数
     * @return 真实引用或明确能力不可用
     * @throws io.lisops.foundation.http.ApiException 当前授权、工具类型或专属参数无效，或真实来源、采集许可、配额、归档不可用
     * @throws org.springframework.dao.DataAccessException 读取当前授权、真实来源或提交证据索引失败
     * @throws IllegalStateException 来源内容损坏、无法编码，或归档预留已到期或被替换
     * @throws IllegalArgumentException 平台或指标来源无法转换为 JSON 快照
     */
    public EvidenceTypes.QueryResult query(EntityId hostId,EvidenceTypes.Query query) {
        freezer.requireAccess(hostId);
        return switch (query.queryType()) {
            case "HOST_SUMMARY" -> freezer.freeze(platform.host(hostId,query));
            case "METRICS" -> freezer.freeze(metrics.read(hostId,query));
            case "RECENT_CHANGES" -> freezer.freeze(platform.changes(hostId,query));
            case "PROCESS_SNAPSHOT","LOG_WINDOW" -> collect(hostId,query);
            case "TASK_RESULTS" -> new EvidenceTypes.QueryResult("CAPABILITY_UNAVAILABLE","TASK_EXECUTION_NOT_IMPLEMENTED",null);
            default -> throw invalid();
        };
    }

    /**
     * 进程和日志使用双维配额和十秒WSS许可，不退回任意命令。
     * @param hostId 授权主机
     * @param query 批准采集参数
     * @return OS来源引用
     * @throws io.lisops.foundation.http.ApiException 当前授权、工具类型或专属参数无效，或真实来源、采集许可、配额、归档不可用
     * @throws org.springframework.dao.DataAccessException 读取当前授权、真实来源或提交证据索引失败
     * @throws IllegalStateException 来源内容损坏、无法编码，或归档预留已到期或被替换
     */
    private EvidenceTypes.QueryResult collect(EntityId hostId,EvidenceTypes.Query query) {
        if (query.collection()==null || !query.queryType().equals(query.collection().evidenceType().name())
                || query.metrics()!=null || query.from()!=null || query.to()!=null) throw invalid();
        return new EvidenceTypes.QueryResult("AVAILABLE","OK",evidence.collect(hostId,query.collection()));
    }

    /**
     * 构造受控诊断来源的类型参数错误。
     * @return 所有受控来源共享的类型参数错误
     */
    static ApiException invalid() { return new ApiException("DIAGNOSTIC_QUERY_INVALID","只读工具参数不符合类型合同",HttpStatus.BAD_REQUEST); }
}
