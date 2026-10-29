package io.lisops.controlplane.evidence.service;

import com.fasterxml.jackson.databind.JsonNode;
import io.lisops.contracts.EntityId;
import io.lisops.controlplane.evidence.dto.EvidenceTypes.Window;
import io.lisops.controlplane.evidence.dto.EvidenceTypes;

/** 定义证据采集、不可变归档与逐读授权的调用合同，执行与事务由实现承担。 */
public interface EvidenceService {

    /**
     * 来源到达及最终交付均核对原许可，迟到或撤权不返回证据引用。
     * @param hostId 授权主机
     * @param collection 批准采集参数
     * @return 已完成归档的引用
     * @throws io.lisops.foundation.http.ApiException 授权、批准参数、双维配额、当前连接、响应内容或归档失败，或交付时原许可失效
     * @throws org.springframework.dao.DataAccessException 实时授权、采集配额或证据索引的数据库操作失败
     * @throws IllegalStateException 来源无法编码、摘要算法不可用，或归档预留已到期或被替换
     */
    EvidenceTypes.Metadata collect(EntityId hostId,EvidenceTypes.Collect collection);

    /**
     * 冻结仅由内部受控来源产生的结果。
     * @param response 真实来源
     * @param window 时间和来源权限版本
     * @return 已归档引用
     * @throws io.lisops.foundation.http.ApiException 当前证据读取动作、主机授权、内容大小或脱敏、私有存储检查不通过
     * @throws org.springframework.dao.DataAccessException 实时授权、采集配额或证据索引的数据库操作失败
     * @throws IllegalStateException 来源无法编码、摘要算法不可用，或归档预留已到期或被替换
     */
    EvidenceTypes.Metadata freeze(EvidenceTypes.Response response,Window window);

    /**
     * 逐读重新授权并验证未过期状态。
     * @param id 证据标识
     * @return 当前可读元数据
     * @throws io.lisops.foundation.http.ApiException 当前授权无效，或引用不存在、未就绪、已经到期
     * @throws org.springframework.dao.DataAccessException 实时授权、采集配额或证据索引的数据库操作失败
     */
    EvidenceTypes.Metadata metadata(EntityId id);

    /**
     * 逐读校验真实字节摘要，返回完整冻结对象。
     * @param id 证据标识
     * @return 完整冻结JSON
     * @throws io.lisops.foundation.http.ApiException 当前授权、引用或对象完整性无效，或私有存储不可用
     * @throws org.springframework.dao.DataAccessException 实时授权、采集配额或证据索引的数据库操作失败
     * @throws IllegalStateException 运行环境无法提供完整性校验所需的 SHA-256 算法
     */
    JsonNode content(EntityId id);
}
