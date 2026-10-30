package io.lisops.foundation.http;

import io.lisops.foundation.config.RuntimeProperties;
import java.time.Instant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/** 在应用就绪时记录统一的服务启动事件及非敏感运行身份。 */
@Component
public final class RuntimeIdentityLog {
    private static final Logger LOG = LoggerFactory.getLogger(RuntimeIdentityLog.class);
    private final RuntimeProperties runtime;

    /**
     * 绑定启动日志所需的非敏感运行属性。
     *
     * @param runtime 当前服务角色、实例和运行边界配置
     */
    public RuntimeIdentityLog(RuntimeProperties runtime) { this.runtime = runtime; }

    /** 输出 UTC 业务时间、服务版本和实例环境，使用框架日志级别字段。 */
    @EventListener(ApplicationReadyEvent.class)
    public void started() {
        LOG.atInfo().addKeyValue("timestamp", Instant.now().toString())
                .addKeyValue("service", runtime.role()).addKeyValue("serviceVersion", "0.1.0-SNAPSHOT")
                .addKeyValue("instanceId", runtime.instanceId()).addKeyValue("environment", runtime.environment())
                .addKeyValue("event", "service.started").addKeyValue("traceId", (Object) null)
                .addKeyValue("spanId", (Object) null).addKeyValue("requestId", (Object) null)
                .addKeyValue("outcome", "started").addKeyValue("durationMs", 0).log("service.started");
    }
}
