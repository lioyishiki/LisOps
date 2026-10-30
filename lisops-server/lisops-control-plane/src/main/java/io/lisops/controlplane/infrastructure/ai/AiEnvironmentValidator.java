package io.lisops.controlplane.infrastructure.ai;

import static io.lisops.foundation.config.EnvironmentConstraints.duration;
import static io.lisops.foundation.config.EnvironmentConstraints.invalid;
import static io.lisops.foundation.config.EnvironmentConstraints.require;

import java.net.URI;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.config.ConfigDataEnvironmentPostProcessor;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;

/** 只为实际选择的 AI 设施执行配置绑定前的严格边界校验。 */
public final class AiEnvironmentValidator implements EnvironmentPostProcessor, Ordered {
    /**
     * 检查最终生效的本设施配置，不触碰其他设施字段。
     *
     * @param environment 配置数据加载后的最终属性环境
     * @param application 当前启动实例，回调不修改其状态
     */
    @Override public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        duration(environment, "lisops.ai.deadline", 1, 10000);
        aiTarget(environment.getProperty("lisops.ai.target", ""));
    }

    /**
     * 要求显式主机和端口的 HTTP(S) 原点，禁止把认证、查询或路径放入 AI 目标。
     *
     * @param address 待校验的 AI 服务目标地址
     * @throws IllegalStateException AI 地址不满足明确协议、主机、端口及无附加内容约束
     */
    private static void aiTarget(String address) {
        try {
            URI target = URI.create(address);
            require(("http".equals(target.getScheme()) || "https".equals(target.getScheme())) && target.getHost() != null
                    && target.getPort() > 0 && target.getPort() <= 65535 && target.getUserInfo() == null
                    && target.getQuery() == null && target.getFragment() == null
                    && (target.getPath() == null || target.getPath().isEmpty()),
                    "lisops.ai.target", "http(s) host and explicit port required");
        } catch (IllegalArgumentException invalidAddress) {
            throw invalid("lisops.ai.target", "http(s) host and explicit port required");
        }
    }


    /** @return 配置数据后处理器之后的固定校验顺序 */
    @Override public int getOrder() { return ConfigDataEnvironmentPostProcessor.ORDER + 1; }
}
