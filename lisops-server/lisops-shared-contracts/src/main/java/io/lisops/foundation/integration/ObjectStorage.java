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

    /** 以外部存储身份创建客户端，并限制连接与响应等待期限。 */
    public ObjectStorage(DependencyProperties dependencies) {
        var configuration = dependencies.store();
        var transport = new OkHttpClient.Builder().callTimeout(configuration.timeout())
                .connectTimeout(configuration.timeout()).readTimeout(configuration.timeout()).build();
        client = MinioClient.builder().endpoint(configuration.endpoint().toString())
                .credentials(configuration.accessKey(), configuration.secretKey()).httpClient(transport, true).build();
    }

    /** 校验项目桶名，仅在桶不存在时创建。 */
    public void createBucket(String bucket) throws Exception {
        bucketName(bucket);
        if (!client.bucketExists(BucketExistsArgs.builder().bucket(bucket).build()))
            client.makeBucket(MakeBucketArgs.builder().bucket(bucket).build());
    }

    /** 校验桶名与相对路径并限制内容为 64 KiB 以内，关闭上传输入流。 */
    public void put(String bucket, String objectPath, byte[] content) throws Exception {
        bucketName(bucket); objectPath(objectPath);
        if (content.length > 65536) throw new IllegalArgumentException("object exceeds foundation limit");
        try (var input = new ByteArrayInputStream(content)) {
            client.putObject(PutObjectArgs.builder().bucket(bucket).object(objectPath)
                    .stream(input, content.length, -1).contentType("application/octet-stream").build());
        }
    }

    /** 读取至大小上限加一字节，拒绝超限对象并关闭下载流。 */
    public byte[] get(String bucket, String objectPath) throws Exception {
        bucketName(bucket); objectPath(objectPath);
        try (var input = client.getObject(GetObjectArgs.builder().bucket(bucket).object(objectPath).build())) {
            byte[] content = input.readNBytes(65537);
            if (content.length > 65536) throw new IllegalArgumentException("object exceeds foundation limit");
            return content;
        }
    }

    /** 校验项目桶名和路径后删除指定对象。 */
    public void deleteObject(String bucket, String objectPath) throws Exception {
        bucketName(bucket); objectPath(objectPath);
        client.removeObject(RemoveObjectArgs.builder().bucket(bucket).object(objectPath).build());
    }

    /** 只允许删除符合项目命名约束的桶。 */
    public void deleteBucket(String bucket) throws Exception {
        bucketName(bucket);
        client.removeBucket(RemoveBucketArgs.builder().bucket(bucket).build());
    }

    /** 尝试列举可访问桶，用于验证存储连接与身份可用性。 */
    public boolean available() throws Exception {
        client.listBuckets();
        return true;
    }

    /** 关闭对象存储客户端及其持有的传输资源。 */
    @PreDestroy public void close() throws Exception { client.close(); }

    /** 限制桶名为项目作用域，避免基础夹具访问任意桶。 */
    private static void bucketName(String bucket) {
        if (!bucket.matches("lisops-[a-z0-9][a-z0-9-]{1,50}[a-z0-9]"))
            throw new IllegalArgumentException("bucket must be project-scoped");
    }

    /** 要求受限字符的相对分段路径，拒绝空段、点段、编码和平台路径绕过。 */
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
