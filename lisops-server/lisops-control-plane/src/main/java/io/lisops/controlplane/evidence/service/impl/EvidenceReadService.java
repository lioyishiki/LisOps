package io.lisops.controlplane.evidence.service.impl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.util.RawValue;
import io.lisops.contracts.EntityId;
import io.lisops.controlplane.evidence.dto.EvidenceTypes;
import io.lisops.controlplane.evidence.dto.StoredEvidence;
import io.lisops.controlplane.evidence.integration.EvidenceObjectStore;
import io.lisops.controlplane.evidence.repository.EvidenceRepository;
import io.lisops.controlplane.evidence.validation.EvidenceDigest;
import io.lisops.controlplane.evidence.validation.EvidenceResponsePolicy;
import io.lisops.controlplane.identity.service.SecurityAccess;
import io.lisops.foundation.http.ApiException;
import io.minio.errors.MinioException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/** 每次读取重新授权、检查TTL并核对对象完整字节，返回的JSON保持归档原字节。 */
@Service
public class EvidenceReadService {
    private final SecurityAccess access;
    private final EvidenceRepository repository;
    private final EvidenceObjectStore objects;
    private final ObjectMapper json;

    /**
     * 注入当前权限、元数据、对象与JSON输出。
     * @param access 当前请求权威
     * @param repository 元数据与TTL
     * @param objects 私有对象
     * @param json 原始JSON输出支持
     */
    public EvidenceReadService(SecurityAccess access,EvidenceRepository repository,EvidenceObjectStore objects,ObjectMapper json) {
        this.access=access; this.repository=repository; this.objects=objects; this.json=json;
    }

    /**
     * 对引用信息逐次核对当前权限和到期边界。
     * @param id 证据标识
     * @return 当前可读引用
     * @throws io.lisops.foundation.http.ApiException 当前证据读取动作或主机授权无效，或引用不存在、尚未就绪、已经到期
     * @throws org.springframework.dao.DataAccessException 读取当前授权或证据索引失败
     */
    public EvidenceTypes.Metadata metadata(EntityId id) { return authorized(id).metadata(); }

    /**
     * 返回完整冻结对象的原始JSON，避免二次浮点编码使对外hash失去可复算性。
     * @param id 证据标识
     * @return 保持归档字节的JSON节点
     * @throws io.lisops.foundation.http.ApiException 当前授权或引用无效，或对象大小、摘要不符、JSON 损坏、私有存储不可用
     * @throws org.springframework.dao.DataAccessException 读取当前授权或证据索引失败
     * @throws IllegalStateException 运行环境无法提供完整性校验所需的 SHA-256 算法
     */
    public JsonNode content(EntityId id) {
        var stored=authorized(id);
        try {
            byte[] content=objects.read(stored.objectKey());
            if (content.length!=stored.metadata().objectSize() || !EvidenceDigest.sha256(content).equals(stored.metadata().sha256()))
                throw new ApiException("EVIDENCE_INTEGRITY_FAILED","证据完整性校验失败",HttpStatus.BAD_GATEWAY);
            json.readTree(content); authorized(id);
            return json.getNodeFactory().pojoNode(new RawValue(new String(content,StandardCharsets.UTF_8)));
        } catch (IOException | GeneralSecurityException | MinioException unavailable) { throw EvidenceResponsePolicy.unavailable("EVIDENCE_STORAGE_UNAVAILABLE"); }
    }

    /**
     * 读取前后均校验，不沿用归档时权限快照放行。
     * @param id 证据标识
     * @return 内部对象定位
     * @throws io.lisops.foundation.http.ApiException 当前证据读取动作或主机授权无效，或引用不存在、尚未就绪、已经到期
     * @throws org.springframework.dao.DataAccessException 读取当前授权或证据索引失败
     */
    private StoredEvidence authorized(EntityId id) {
        access.requireAction("evidence:read"); var stored=repository.find(id); access.requireHost(stored.metadata().hostId()); return stored;
    }
}
