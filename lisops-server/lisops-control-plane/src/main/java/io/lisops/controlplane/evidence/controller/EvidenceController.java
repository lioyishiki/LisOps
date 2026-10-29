package io.lisops.controlplane.evidence.controller;

import com.fasterxml.jackson.databind.JsonNode;
import io.lisops.contracts.EntityId;
import io.lisops.controlplane.evidence.dto.EvidenceTypes;
import io.lisops.controlplane.evidence.service.DiagnosticQueryService;
import io.lisops.controlplane.evidence.service.EvidenceService;
import io.lisops.foundation.http.ApiResponse;
import io.lisops.foundation.security.RequiresAction;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 暴露类型化采集和受控诊断查询，不接受命令、任意路径或MetricQL。 */
@RestController
@RequestMapping("/api/v1")
public class EvidenceController {
    private final EvidenceService evidence;
    private final DiagnosticQueryService queries;
    /**
     * 注入归档与只读工具用例。
     * @param evidence 可信采集和证据读取
     * @param queries 受控诊断来源
     */
    public EvidenceController(EvidenceService evidence,DiagnosticQueryService queries) { this.evidence=evidence; this.queries=queries; }
    /**
     * 申请一次当前授权的OS证据采集。
     * @param hostId 主机
     * @param collection 进程或日志批准参数
     * @return 可引用证据元数据
     * @throws io.lisops.foundation.http.ApiException 当前授权、请求合同、来源、配额、引用期限、完整性或私有归档检查失败
     * @throws org.springframework.dao.DataAccessException 对应实时授权、采集配额、来源或证据索引的数据库操作失败
     * @throws IllegalStateException 内容无法编码或校验摘要，或归档预留失效
     */
    @PostMapping("/hosts/{hostId}/evidence") @RequiresAction("evidence:read")
    public ApiResponse<EvidenceTypes.Metadata> collect(@PathVariable EntityId hostId,@Valid @RequestBody EvidenceTypes.Collect collection) {
        return ApiResponse.success(evidence.collect(hostId,collection));
    }
    /**
     * 每次重新授权读取引用元数据。
     * @param id 证据标识
     * @return 未过期元数据
     * @throws io.lisops.foundation.http.ApiException 当前授权、请求合同、来源、配额、引用期限、完整性或私有归档检查失败
     * @throws org.springframework.dao.DataAccessException 对应实时授权、采集配额、来源或证据索引的数据库操作失败
     */
    @GetMapping("/evidence/{id}") @RequiresAction("evidence:read")
    public ApiResponse<EvidenceTypes.Metadata> metadata(@PathVariable EntityId id) { return ApiResponse.success(evidence.metadata(id)); }
    /**
     * 当前权限核验后私有下载并校验hash，返回完整冻结JSON。
     * @param id 证据标识
     * @return 冻结来源及内容
     * @throws io.lisops.foundation.http.ApiException 当前授权、请求合同、来源、配额、引用期限、完整性或私有归档检查失败
     * @throws org.springframework.dao.DataAccessException 对应实时授权、采集配额、来源或证据索引的数据库操作失败
     * @throws IllegalStateException 内容无法编码或校验摘要，或归档预留失效
     */
    @GetMapping("/evidence/{id}/content") @RequiresAction("evidence:read")
    public ApiResponse<JsonNode> content(@PathVariable EntityId id) { return ApiResponse.success(evidence.content(id)); }
    /**
     * 调用固定只读工具并归档真实结果。
     * @param hostId 主机
     * @param query 固定类型参数
     * @return 证据或明确能力不可用
     * @throws io.lisops.foundation.http.ApiException 当前授权、请求合同、来源、配额、引用期限、完整性或私有归档检查失败
     * @throws org.springframework.dao.DataAccessException 对应实时授权、采集配额、来源或证据索引的数据库操作失败
     * @throws IllegalStateException 内容无法编码或校验摘要，或归档预留失效
     * @throws IllegalArgumentException 真实平台或指标来源无法转换为 JSON 快照
     */
    @PostMapping("/hosts/{hostId}/diagnostic-query") @RequiresAction("evidence:read")
    public ApiResponse<EvidenceTypes.QueryResult> query(@PathVariable EntityId hostId,@Valid @RequestBody EvidenceTypes.Query query) { return ApiResponse.success(queries.query(hostId,query)); }
}
