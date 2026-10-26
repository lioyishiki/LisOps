package io.lisops.foundation.integration;

import io.minio.BucketExistsArgs;
import io.minio.GetObjectArgs;
import io.minio.MakeBucketArgs;
import io.minio.MinioClient;
import io.minio.PutObjectArgs;
import io.minio.RemoveBucketArgs;
import io.minio.RemoveObjectArgs;
import jakarta.annotation.PreDestroy;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import okhttp3.OkHttpClient;
import org.springframework.stereotype.Component;

/** 封装项目作用域对象存储操作，约束桶名、对象路径及基础对象大小。 */
@Component
public class ObjectStorage {
    private final MinioClient client;

    /**
     * 以外部存储身份创建客户端，并限制连接与响应等待期限。
     *
     * @param dependencies 外部依赖地址、身份及有界超时配置
     */
    public ObjectStorage(DependencyProperties dependencies) {
        var configuration = dependencies.store();
        var transport = new OkHttpClient.Builder().callTimeout(configuration.timeout())
                .connectTimeout(configuration.timeout()).readTimeout(configuration.timeout()).build();
        client = MinioClient.builder().endpoint(configuration.endpoint().toString())
                .credentials(configuration.accessKey(), configuration.secretKey()).httpClient(transport, true).build();
    }

    /**
     * 校验项目桶名，仅在桶不存在时创建。
     *
     * @param bucket 必须使用 lisops- 项目前缀的存储桶名
     * @throws Exception 对象存储服务请求、数据流或客户端资源操作失败
     */
    public void createBucket(String bucket) throws Exception {
        bucketName(bucket);
        if (!client.bucketExists(BucketExistsArgs.builder().bucket(bucket).build()))
            client.makeBucket(MakeBucketArgs.builder().bucket(bucket).build());
    }

    /**
     * 校验桶名与相对路径并限制内容为 64 KiB 以内，关闭上传输入流。
     *
     * @param bucket 必须使用 lisops- 项目前缀的存储桶名
     * @param objectPath 经限制的相对对象路径，不允许点段、编码或绝对路径
     * @param content 需要上传的完整对象字节，最多 65536 字节
     * @throws Exception 对象存储服务请求、数据流或客户端资源操作失败
     * @throws IllegalArgumentException 对象内容超过 65536 字节，或桶名及路径不合法
     */
    public void put(String bucket, String objectPath, byte[] content) throws Exception {
        bucketName(bucket); objectPath(objectPath);
        if (content.length > 65536) throw new IllegalArgumentException("object exceeds foundation limit");
        try (var input = new ByteArrayInputStream(content)) {
            client.putObject(PutObjectArgs.builder().bucket(bucket).object(objectPath)
                    .stream(input, content.length, -1).contentType("application/octet-stream").build());
        }
    }

    /**
     * 读取至大小上限加一字节，拒绝超限对象并关闭下载流。
     *
     * @param bucket 必须使用 lisops- 项目前缀的存储桶名
     * @param objectPath 经限制的相对对象路径，不允许点段、编码或绝对路径
     * @return 不超过 65536 字节的对象完整内容，合法空对象返回空数组
     * @throws Exception 对象存储服务请求、数据流或客户端资源操作失败
     * @throws IllegalArgumentException 下载对象超过 65536 字节，或桶名及路径不合法
     */
    public byte[] get(String bucket, String objectPath) throws Exception {
        bucketName(bucket); objectPath(objectPath);
        try (var input = client.getObject(GetObjectArgs.builder().bucket(bucket).object(objectPath).build())) {
            byte[] content = input.readNBytes(65537);
            if (content.length > 65536) throw new IllegalArgumentException("object exceeds foundation limit");
            return content;
        }
    }

    /**
     * 校验项目桶名和路径后删除指定对象。
     *
     * @param bucket 必须使用 lisops- 项目前缀的存储桶名
     * @param objectPath 经限制的相对对象路径，不允许点段、编码或绝对路径
     * @throws Exception 对象存储服务请求、数据流或客户端资源操作失败
     */
    public void deleteObject(String bucket, String objectPath) throws Exception {
        bucketName(bucket); objectPath(objectPath);
        client.removeObject(RemoveObjectArgs.builder().bucket(bucket).object(objectPath).build());
    }

    /**
     * 只允许删除符合项目命名约束的桶。
     *
     * @param bucket 必须使用 lisops- 项目前缀的存储桶名
     * @throws Exception 对象存储服务请求、数据流或客户端资源操作失败
     */
    public void deleteBucket(String bucket) throws Exception {
        bucketName(bucket);
        client.removeBucket(RemoveBucketArgs.builder().bucket(bucket).build());
    }

    /**
     * 尝试列举可访问桶，用于验证存储连接与身份可用性。
     *
     * @return 存储身份能够成功列举桶时为 true，访问失败以异常体现
     * @throws Exception 对象存储服务请求、数据流或客户端资源操作失败
     */
    public boolean available() throws Exception {
        client.listBuckets();
        return true;
    }

    /**
     * 关闭对象存储客户端及其持有的传输资源。
     *
     * @throws Exception 对象存储服务请求、数据流或客户端资源操作失败
     */
    @PreDestroy public void close() throws Exception { client.close(); }

    /**
     * 限制桶名为项目作用域，避免基础夹具访问任意桶。
     *
     * @param bucket 必须使用 lisops- 项目前缀的存储桶名
     * @throws IllegalArgumentException 桶名不属于允许的项目作用域
     */
    private static void bucketName(String bucket) {
        if (!bucket.matches("lisops-[a-z0-9][a-z0-9-]{1,50}[a-z0-9]"))
            throw new IllegalArgumentException("bucket must be project-scoped");
    }

    /**
     * 要求受限字符的相对分段路径，拒绝空段、点段、编码和平台路径绕过。
     *
     * @param objectPath 经限制的相对对象路径，不允许点段、编码或绝对路径
     * @throws IllegalArgumentException 相对路径缺失、超长或包含绝对路径、点段及编码绕过形式
     */
    public static void objectPath(String objectPath) {
        if (objectPath == null || objectPath.isEmpty() || objectPath.startsWith("/")
                || objectPath.getBytes(StandardCharsets.UTF_8).length > 512
                || objectPath.contains("\\") || objectPath.contains("%") || objectPath.contains(":"))
            throw new IllegalArgumentException("object path invalid");
        for (String segment : objectPath.split("/", -1)) {
            if (segment.isEmpty() || segment.equals(".") || segment.equals("..")
                    || !segment.matches("[A-Za-z0-9_.-]+")) throw new IllegalArgumentException("object path invalid");
        }
    }
}
