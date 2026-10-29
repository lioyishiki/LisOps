package io.lisops.controlplane.evidence.service.impl;

import io.lisops.controlplane.evidence.integration.EvidenceObjectStore;
import io.lisops.controlplane.evidence.repository.EvidenceRepository;
import io.minio.errors.MinioException;
import java.io.IOException;
import java.security.GeneralSecurityException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/** 每轮有界清理到期和归档失败对象，删除失败保留持久重试意图。 */
@Service
public class EvidenceRetentionService {
    private static final Logger LOG=LoggerFactory.getLogger(EvidenceRetentionService.class);
    private final EvidenceRepository repository;
    private final EvidenceObjectStore objects;

    /**
     * 注入清理台账与私有对象删除边界。
     * @param repository 清理租约与退避
     * @param objects 对象删除
     */
    public EvidenceRetentionService(EvidenceRepository repository,EvidenceObjectStore objects) { this.repository=repository; this.objects=objects; }

    /**
     * 每轮最多20个对象；PG收尾失败保留租约，不能错误声明清理完成。
     * @throws org.springframework.dao.DataAccessException 领取、完成或保留清理重试意图以及回收配额历史失败
     */
    @Scheduled(fixedDelay=10000)
    public void cleanup() {
        for (int count=0;count<20;count++) {
            var stored=repository.claimCleanup(); if (stored==null) break;
            try { objects.delete(stored.objectKey()); repository.deleted(stored.metadata().evidenceId()); }
            catch (IOException | GeneralSecurityException | MinioException failure) {
                repository.cleanupFailed(stored.metadata().evidenceId()); LOG.warn("evidence cleanup pending evidenceId={}",stored.metadata().evidenceId());
            }
        }
        repository.cleanupQuotaHistory();
    }
}
