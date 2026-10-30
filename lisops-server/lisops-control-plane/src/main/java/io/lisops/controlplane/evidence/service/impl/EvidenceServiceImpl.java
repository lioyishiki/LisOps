package io.lisops.controlplane.evidence.service.impl;

import com.fasterxml.jackson.databind.JsonNode;
import io.lisops.contracts.EntityId;
import io.lisops.controlplane.evidence.dto.EvidenceTypes.Window;
import io.lisops.controlplane.evidence.dto.EvidenceTypes;
import io.lisops.controlplane.evidence.integration.EvidenceGatewayClient;
import io.lisops.controlplane.evidence.service.EvidenceService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;

/** 编排真实采集与交付许可，归档、逐读完整性和生命周期分别由专责组件履行。 */
@Service("evidenceService")
public class EvidenceServiceImpl implements EvidenceService {
    private static final Logger LOG=LoggerFactory.getLogger(EvidenceService.class);
    private final EvidenceRequestAuthorizer authorizer;
    private final EvidenceGatewayClient gateway;
    private final EvidenceArchiveService archive;
    private final EvidenceReadService reader;

    /**
     * 注入可信采集和独立归档、读取用例。
     * @param authorizer 当前采集许可与配额
     * @param gateway 当前WSS来源
     * @param archive 不可变归档
     * @param reader 逐读授权及完整性
     */
    public EvidenceServiceImpl(EvidenceRequestAuthorizer authorizer,EvidenceGatewayClient gateway,EvidenceArchiveService archive,EvidenceReadService reader) {
        this.authorizer=authorizer; this.gateway=gateway; this.archive=archive; this.reader=reader;
    }

    /**
     * 来源到达及最终交付均核对原许可，迟到或撤权不返回证据引用。
     * @param hostId 授权主机
     * @param collection 批准采集参数
     * @return 已完成归档的引用
     * @throws io.lisops.foundation.http.ApiException 授权、批准参数、双维配额、当前连接、响应内容或归档失败，或交付时原许可失效
     * @throws org.springframework.dao.DataAccessException 实时授权、采集配额或证据索引的数据库操作失败
     * @throws IllegalStateException 来源无法编码、摘要算法不可用，或归档预留已到期或被替换
     */
    public EvidenceTypes.Metadata collect(EntityId hostId,EvidenceTypes.Collect collection) {
        var request=authorizer.authorize(hostId,collection);
        try {
            var response=gateway.collect(request); authorizer.validateResponse(request,response);
            authorizer.reauthorize(request);
            var metadata=archive.store(response,request.authorization(),new Window(collection.start(),collection.end(),request.authorization().permissionVersion()));
            authorizer.reauthorize(request); return metadata;
        } finally {
            try { authorizer.release(request); }
            catch (DataAccessException unavailable) { LOG.warn("evidence quota release deferred correlationId={}",request.correlationId()); }
        }
    }

    /**
     * 冻结仅由内部受控来源产生的结果。
     * @param response 真实来源
     * @param window 时间和来源权限版本
     * @return 已归档引用
     * @throws io.lisops.foundation.http.ApiException 当前证据读取动作、主机授权、内容大小或脱敏、私有存储检查不通过
     * @throws org.springframework.dao.DataAccessException 实时授权、采集配额或证据索引的数据库操作失败
     * @throws IllegalStateException 来源无法编码、摘要算法不可用，或归档预留已到期或被替换
     */
    public EvidenceTypes.Metadata freeze(EvidenceTypes.Response response,Window window) { return archive.freeze(response,window); }

    /**
     * 逐读重新授权并验证未过期状态。
     * @param id 证据标识
     * @return 当前可读元数据
     * @throws io.lisops.foundation.http.ApiException 当前授权无效，或引用不存在、未就绪、已经到期
     * @throws org.springframework.dao.DataAccessException 实时授权、采集配额或证据索引的数据库操作失败
     */
    public EvidenceTypes.Metadata metadata(EntityId id) { return reader.metadata(id); }

    /**
     * 逐读校验真实字节摘要，返回完整冻结对象。
     * @param id 证据标识
     * @return 完整冻结JSON
     * @throws io.lisops.foundation.http.ApiException 当前授权、引用或对象完整性无效，或私有存储不可用
     * @throws org.springframework.dao.DataAccessException 实时授权、采集配额或证据索引的数据库操作失败
     * @throws IllegalStateException 运行环境无法提供完整性校验所需的 SHA-256 算法
     */
    public JsonNode content(EntityId id) { return reader.content(id); }

}
