package io.lisops.foundation.integration;

import io.lisops.foundation.http.ApiResponse;
import io.lisops.foundation.registry.ServiceRegistry;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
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

/** 仅供控制面基础测试的对象存储、时序和服务发现联调入口。 */
@RestController
@Profile("foundation-test")
@ConditionalOnProperty(name = "lisops.role", havingValue = "control-plane")
@RequestMapping("/internal/foundation")
public class FixtureIntegrationController {
    private final ObjectStorage objects;
    private final TimeSeriesClient metrics;
    private final ServiceRegistry registry;

    /**
     * 绑定存储、时序和服务发现组件，仅在基础测试配置中暴露联调入口。
     *
     * @param objects 只允许项目作用域桶和相对路径的对象存储客户端
     * @param metrics 时序数据库基础写入与查询客户端
     * @param registry 按当前环境注册及发现健康服务实例的组件
     */
    public FixtureIntegrationController(ObjectStorage objects, TimeSeriesClient metrics, ServiceRegistry registry) {
        this.objects = objects;
        this.metrics = metrics;
        this.registry = registry;
    }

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

    /**
     * 时序联调使用的受限环境标签及样本值。
     *
     * @param environment 合成样本的环境标签，用于限定时序查询范围
     * @param measurement 合成时序样本值，必须是有限浮点数
     */
    public record MetricFixture(@NotBlank @Pattern(regexp = "[a-z0-9-]{1,40}") String environment, double measurement) {}
    /**
     * 写入合成环境样本后查询对应指标，验证时序链路。
     *
     * @param fixture 受限测试环境标签及合成时序样本
     * @return 刚写入的合成样本对应时序查询 JSON 的统一响应
     * @throws Exception 合成样本写入、时序查询或结果 JSON 解析失败
     */
    @PostMapping("/metric")
    public ApiResponse<?> metric(@Valid @RequestBody MetricFixture fixture) throws Exception {
        metrics.writeSynthetic(fixture.environment(), fixture.measurement());
        return ApiResponse.success(metrics.query("lisops_foundation_fixture{environment=\"" + fixture.environment() + "\"}"));
    }

    /**
     * 返回当前环境控制面健康实例的公开元数据。
     *
     * @return 当前环境健康控制面实例元数据列表，未发现实例时列表为空
     * @throws Exception 健康控制面实例的服务发现请求失败
     */
    @PostMapping("/discovery")
    public ApiResponse<?> discovery() throws Exception {
        var instances = registry.instances("control-plane").stream().map(instance -> instance.getMetadata()).toList();
        return ApiResponse.success(Map.of("instances", instances));
    }
}
