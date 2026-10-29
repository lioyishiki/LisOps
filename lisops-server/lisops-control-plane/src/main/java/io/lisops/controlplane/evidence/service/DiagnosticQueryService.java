package io.lisops.controlplane.evidence.service;

import io.lisops.contracts.EntityId;
import io.lisops.controlplane.evidence.dto.EvidenceTypes;

/** 定义受控只读诊断来源的查询与冻结的调用合同，执行与事务由实现承担。 */
public interface DiagnosticQueryService {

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
    EvidenceTypes.QueryResult query(EntityId hostId,EvidenceTypes.Query query);
}
