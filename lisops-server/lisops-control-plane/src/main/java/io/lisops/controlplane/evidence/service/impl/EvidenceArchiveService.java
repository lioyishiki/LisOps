package io.lisops.controlplane.evidence.service.impl;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.lisops.contracts.EntityId;
import io.lisops.controlplane.evidence.dto.EvidenceTypes;
import io.lisops.controlplane.evidence.dto.StoredEvidence;
import io.lisops.controlplane.evidence.integration.EvidenceObjectStore;
import io.lisops.controlplane.evidence.repository.EvidenceRepository;
import io.lisops.controlplane.evidence.validation.EvidenceDigest;
import io.lisops.controlplane.evidence.validation.EvidenceLogSanitizer;
import io.lisops.controlplane.evidence.validation.EvidenceResponsePolicy;
import io.lisops.controlplane.identity.service.SecurityAccess;
import io.lisops.foundation.http.ApiException;
import io.minio.errors.MinioException;
import java.io.IOException;
import java.security.GeneralSecurityException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/** 上传前预留清理意图，完整私有对象与PG索引均成功后才发布引用。 */
@Service
public class EvidenceArchiveService {
    private final EvidenceRepository repository;
    private final EvidenceObjectStore objects;
    private final SecurityAccess access;
    private final ObjectMapper json;

    /**
     * 注入归档事务、对象存储、当前授权与固定编码。
     * @param repository 来源和清理台账
     * @param objects 私有对象存储
     * @param access 当前主体与资源权限
     * @param json 冻结JSON编码器
     */
    public EvidenceArchiveService(EvidenceRepository repository,EvidenceObjectStore objects,SecurityAccess access,ObjectMapper json) {
        this.repository=repository; this.objects=objects; this.access=access; this.json=json;
    }

    /**
     * 平台查询来源不能从HTTP自报授权快照。
     * @param response 当前用例的真实读取结果
     * @param window 时间与来源权限版本
     * @return 已归档引用
     * @throws io.lisops.foundation.http.ApiException 当前授权无效、日志脱敏失败、内容超限，或私有存储不可用
     * @throws org.springframework.dao.DataAccessException 读取当前授权、预留或开放证据索引失败
     * @throws IllegalStateException 内容摘要或 JSON 编码失败，或证据预留已到期或被替换
     */
    public EvidenceTypes.Metadata freeze(EvidenceTypes.Response response,EvidenceTypes.Window window) {
        access.requireAction("evidence:read"); access.requireHost(response.hostId());
        var principal=access.current();
        var authorization=new EvidenceTypes.Authorization(principal.userId(),response.hostId(),"evidence:read",principal.recoveryGeneration(),window.permissionVersion(),"evidence-v1");
        return store(response,authorization,window);
    }

    /**
     * 接收时间由Gateway或平台来源冻结，TTL不因对象上传和重试而延长。
     * @param response 已验证来源
     * @param authorization Java可信权限快照
     * @param window 真实读取窗口
     * @return 完成对象与索引提交的引用
     * @throws io.lisops.foundation.http.ApiException 当前授权无效、日志脱敏失败、内容超限，或私有存储不可用
     * @throws org.springframework.dao.DataAccessException 读取当前授权、预留或开放证据索引失败
     * @throws IllegalStateException 内容摘要或 JSON 编码失败，或证据预留已到期或被替换
     */
    public EvidenceTypes.Metadata store(EvidenceTypes.Response response,EvidenceTypes.Authorization authorization,EvidenceTypes.Window window) {
        byte[] frozen=encode(EvidenceLogSanitizer.sanitized(response));
        if (frozen.length>262144) throw new ApiException("EVIDENCE_TOO_LARGE","证据超出归档上限",HttpStatus.PAYLOAD_TOO_LARGE);
        EntityId id=repository.newIdentity(); var receivedAt=response.receivedAt();
        var metadata=new EvidenceTypes.Metadata(id,response.hostId(),response.agentId(),response.connectionEpoch(),response.correlationId(),
                response.evidenceType(),response.source(),EvidenceDigest.sha256(frozen),frozen.length,response.collectedAt(),receivedAt,receivedAt.plusSeconds(604800),
                window.from(),window.to(),response.truncated(),response.quality());
        var stored=new StoredEvidence(metadata,"evidence/"+id+".json"); repository.reserve(stored,authorization);
        upload(stored,frozen); return metadata;
    }

    /**
     * 读回完整字节后开放索引；失败对象保留RESERVED由后台清理。
     * @param stored 预留元数据与内部键
     * @param frozen 已脱敏完整字节
     * @throws io.lisops.foundation.http.ApiException 上传或读回校验失败、私有桶策略不符，或交付前授权已失效
     * @throws org.springframework.dao.DataAccessException 读取当前授权、预留或开放证据索引失败
     * @throws IllegalStateException 内容摘要或 JSON 编码失败，或证据预留已到期或被替换
     */
    private void upload(StoredEvidence stored,byte[] frozen) {
        try {
            objects.create(stored.objectKey(),frozen);
            if (!stored.metadata().sha256().equals(EvidenceDigest.sha256(objects.read(stored.objectKey())))) throw new IOException("EVIDENCE_UPLOAD_HASH_MISMATCH");
            access.requireAction("evidence:read"); access.requireHost(stored.metadata().hostId());
            repository.ready(stored.metadata().evidenceId());
        } catch (IOException | GeneralSecurityException | MinioException unavailable) { throw EvidenceResponsePolicy.unavailable("EVIDENCE_STORAGE_UNAVAILABLE"); }
    }

    /**
     * 编码异常不能返回成功引用。
     * @param response 已验证且脱敏的来源
     * @return 冻结UTF-8字节
     * @throws IllegalStateException 已验证来源无法编码为冻结 JSON 字节
     */
    private byte[] encode(EvidenceTypes.Response response) {
        try { return json.writeValueAsBytes(response); }
        catch (JsonProcessingException failure) { throw new IllegalStateException("Evidence cannot encode",failure); }
    }
}
