package io.lisops.controlplane.infrastructure.timeseries;

import io.lisops.foundation.http.ApiResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 仅供控制面基础测试的时序设施联调入口。 */
@RestController
@Profile("foundation-test")
@ConditionalOnProperty(name = "lisops.role", havingValue = "control-plane")
@RequestMapping("/internal/foundation")
public class MetricFixtureController {
    private final TimeSeriesClient metrics;

    /**
     * 仅暴露本设施的隔离联调能力。
     *
     * @param metrics 本设施现有客户端，资源生命周期由 Spring 管理
     */
    public MetricFixtureController(TimeSeriesClient metrics) { this.metrics = metrics; }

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

}
