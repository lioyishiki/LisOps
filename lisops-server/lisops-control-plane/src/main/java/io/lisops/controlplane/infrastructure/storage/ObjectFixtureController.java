package io.lisops.controlplane.infrastructure.storage;

import io.lisops.foundation.http.ApiResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 仅供控制面基础测试的对象存储设施联调入口。 */
@RestController
@Profile("foundation-test")
@ConditionalOnProperty(name = "lisops.role", havingValue = "control-plane")
@RequestMapping("/internal/foundation")
public class ObjectFixtureController {
    private final ObjectStorage objects;

    /**
     * 仅暴露本设施的隔离联调能力。
     *
     * @param objects 本设施现有客户端，资源生命周期由 Spring 管理
     */
    public ObjectFixtureController(ObjectStorage objects) { this.objects = objects; }

    /**
     * 独立桶、相对对象路径和文本夹具，所有字段受大小约束。
     *
     * @param bucket 必须使用 lisops- 项目前缀的存储桶名
     * @param path 对象存储中的受限相对路径，后续仍须执行路径校验
     * @param text 最多 65536 字符的对象夹具文本，上传时另受 65536 字节的 UTF-8 大小限制
     */
    public record ObjectFixture(@NotBlank @Size(max = 63) String bucket,
                                @NotBlank @Size(max = 512) String path,
                                @NotNull @Size(max = 65536) String text) {}
    /**
     * 写入并读回独立夹具对象，返回摘要及长度，并在成功或异常时清理对象与桶。
     *
     * @param fixture 独立测试桶、相对路径及有界文本内容
     * @return 读回对象的 SHA-256 和字节长度，返回前总会尝试清理夹具对象及桶
     * @throws Exception 对象存储请求、流操作、摘要计算或夹具清理失败
     */
    @PostMapping("/object")
    public ApiResponse<?> object(@Valid @RequestBody ObjectFixture fixture) throws Exception {
        ObjectStorage.objectPath(fixture.path());
        objects.createBucket(fixture.bucket());
        byte[] original = fixture.text().getBytes(StandardCharsets.UTF_8);
        try {
            objects.put(fixture.bucket(), fixture.path(), original);
            byte[] downloaded = objects.get(fixture.bucket(), fixture.path());
            return ApiResponse.success(Map.of("sha256", HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(downloaded)), "length", downloaded.length));
        } finally {
            try { objects.deleteObject(fixture.bucket(), fixture.path()); }
            finally { objects.deleteBucket(fixture.bucket()); }
        }
    }

}
