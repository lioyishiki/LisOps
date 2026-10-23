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

@Component
public class ObjectStorage {
    private final MinioClient client;

    public ObjectStorage(DependencyProperties dependencies) {
        var configuration = dependencies.store();
        var transport = new OkHttpClient.Builder().callTimeout(configuration.timeout())
                .connectTimeout(configuration.timeout()).readTimeout(configuration.timeout()).build();
        client = MinioClient.builder().endpoint(configuration.endpoint().toString())
                .credentials(configuration.accessKey(), configuration.secretKey()).httpClient(transport, true).build();
    }

    public void createBucket(String bucket) throws Exception {
        bucketName(bucket);
        if (!client.bucketExists(BucketExistsArgs.builder().bucket(bucket).build()))
            client.makeBucket(MakeBucketArgs.builder().bucket(bucket).build());
    }

    public void put(String bucket, String objectPath, byte[] content) throws Exception {
        bucketName(bucket); objectPath(objectPath);
        if (content.length > 65536) throw new IllegalArgumentException("object exceeds foundation limit");
        try (var input = new ByteArrayInputStream(content)) {
            client.putObject(PutObjectArgs.builder().bucket(bucket).object(objectPath)
                    .stream(input, content.length, -1).contentType("application/octet-stream").build());
        }
    }

    public byte[] get(String bucket, String objectPath) throws Exception {
        bucketName(bucket); objectPath(objectPath);
        try (var input = client.getObject(GetObjectArgs.builder().bucket(bucket).object(objectPath).build())) {
            byte[] content = input.readNBytes(65537);
            if (content.length > 65536) throw new IllegalArgumentException("object exceeds foundation limit");
            return content;
        }
    }

    public void deleteObject(String bucket, String objectPath) throws Exception {
        bucketName(bucket); objectPath(objectPath);
        client.removeObject(RemoveObjectArgs.builder().bucket(bucket).object(objectPath).build());
    }

    public void deleteBucket(String bucket) throws Exception {
        bucketName(bucket);
        client.removeBucket(RemoveBucketArgs.builder().bucket(bucket).build());
    }

    public boolean available() throws Exception {
        client.listBuckets();
        return true;
    }

    @PreDestroy public void close() throws Exception { client.close(); }

    private static void bucketName(String bucket) {
        if (!bucket.matches("lisops-[a-z0-9][a-z0-9-]{1,50}[a-z0-9]"))
            throw new IllegalArgumentException("bucket must be project-scoped");
    }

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
