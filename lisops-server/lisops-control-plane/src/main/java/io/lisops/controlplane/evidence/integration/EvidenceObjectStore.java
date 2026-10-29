package io.lisops.controlplane.evidence.integration;

import io.lisops.foundation.config.RuntimeProperties;
import io.lisops.foundation.integration.DependencyProperties;
import io.minio.BucketExistsArgs;
import io.minio.GetBucketPolicyArgs;
import io.minio.GetObjectArgs;
import io.minio.MakeBucketArgs;
import io.minio.MinioClient;
import io.minio.PutObjectArgs;
import io.minio.RemoveObjectArgs;
import io.minio.errors.ErrorResponseException;
import io.minio.errors.MinioException;
import jakarta.annotation.PreDestroy;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.util.Map;
import okhttp3.OkHttpClient;
import org.springframework.stereotype.Component;

/** 证据专用私有桶；对象只允许条件创建，不提供覆盖或预签名下载入口。 */
@Component
public class EvidenceObjectStore {
    private final MinioClient client;
    private final String bucket;
    /**
     * 绑定环境隔离桶和有界客户端。
     * @param runtime 当前部署环境
     * @param dependencies 外部MinIO身份
     * @throws IllegalArgumentException 对象存储端点、身份或客户端超时配置不符合 SDK 约束
     */
    public EvidenceObjectStore(RuntimeProperties runtime,DependencyProperties dependencies) {
        var configuration=dependencies.store(); bucket="lisops-"+runtime.environment()+"-evidence";
        var transport=new OkHttpClient.Builder().callTimeout(configuration.timeout()).connectTimeout(configuration.timeout()).readTimeout(configuration.timeout()).build();
        client=MinioClient.builder().endpoint(configuration.endpoint().toString()).credentials(configuration.accessKey(),configuration.secretKey()).httpClient(transport,true).build();
    }
    /**
     * 验证无桶策略后以If-None-Match创建唯一对象。
     * @param objectKey 服务器生成的唯一键
     * @param content 最多256KiB的冻结JSON
     * @throws IOException 传输或私有桶策略不符合合同
     * @throws GeneralSecurityException 请求签名失败
     * @throws MinioException MinIO拒绝创建或返回错误
     * @throws IllegalArgumentException 冻结对象为空或超过 256KiB
     */
    public void create(String objectKey,byte[] content) throws IOException,GeneralSecurityException,MinioException {
        if (content.length<1 || content.length>262144) throw new IllegalArgumentException("Evidence object size invalid");
        privateBucket();
        try (var input=new ByteArrayInputStream(content)) {
            client.putObject(PutObjectArgs.builder().bucket(bucket).object(objectKey).extraHeaders(Map.of("If-None-Match","*"))
                    .stream(input,content.length,-1).contentType("application/json").build());
        }
    }
    /**
     * 直接受控读取，不向浏览器暴露对象键或URL。
     * @param objectKey 元数据中的可信键
     * @return 有界完整对象
     * @throws IOException 传输、大小或私有策略检查失败
     * @throws GeneralSecurityException 请求签名失败
     * @throws MinioException MinIO拒绝读取
     */
    public byte[] read(String objectKey) throws IOException,GeneralSecurityException,MinioException {
        privateBucket();
        try (var input=client.getObject(GetObjectArgs.builder().bucket(bucket).object(objectKey).build())) {
            byte[] content=input.readNBytes(262145);
            if (content.length>262144) throw new IOException("EVIDENCE_OBJECT_TOO_LARGE");
            return content;
        }
    }
    /**
     * 幂等删除到期或未完成归档对象。
     * @param objectKey 可信对象键
     * @throws IOException 删除传输失败
     * @throws GeneralSecurityException 请求签名失败
     * @throws MinioException 删除失败，调用方保留重试台账
     */
    public void delete(String objectKey) throws IOException,GeneralSecurityException,MinioException { client.removeObject(RemoveObjectArgs.builder().bucket(bucket).object(objectKey).build()); }
    /**
     * 默认无策略桶是私有桶；已有策略一律停止使用，避免匿名可读配置漂移。
     * @throws IOException 传输失败或桶存在非私有策略
     * @throws GeneralSecurityException 请求签名失败
     * @throws MinioException 建桶或策略查询失败
     */
    private synchronized void privateBucket() throws IOException,GeneralSecurityException,MinioException {
        if (!client.bucketExists(BucketExistsArgs.builder().bucket(bucket).build())) {
            try { client.makeBucket(MakeBucketArgs.builder().bucket(bucket).build()); }
            catch (ErrorResponseException collision) { if (!"BucketAlreadyOwnedByYou".equals(collision.errorResponse().code())) throw collision; }
        }
        try {
            String policy=client.getBucketPolicy(GetBucketPolicyArgs.builder().bucket(bucket).build());
            if (policy!=null && !policy.isBlank()) throw new IOException("EVIDENCE_BUCKET_POLICY_FORBIDDEN");
        } catch (ErrorResponseException absent) {
            if (!"NoSuchBucketPolicy".equals(absent.errorResponse().code())) throw absent;
        }
    }
    /**
     * 停止对象存储传输。
     * @throws Exception 关闭客户端失败
     */
    @PreDestroy public void close() throws Exception { client.close(); }
}
