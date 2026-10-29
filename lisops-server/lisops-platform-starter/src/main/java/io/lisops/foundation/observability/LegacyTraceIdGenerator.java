package io.lisops.foundation.observability;

import io.opentelemetry.context.Context;
import io.opentelemetry.context.ContextKey;
import io.opentelemetry.sdk.trace.IdGenerator;

/** 通过 SDK 扩展点保留旧 X-Trace-Id 根链路关联，不伪造远端父跨度。 */
final class LegacyTraceIdGenerator implements IdGenerator {
    private static final ContextKey<String> LEGACY_TRACE_ID = ContextKey.named("lisops.validated-legacy-trace-id");
    private final IdGenerator random = IdGenerator.random();

    /**
     * 仅由完成格式和非零校验的 HTTP 边界建立兼容根上下文。
     *
     * @param traceId 已验证的旧关联标识；没有可用标识时为 null
     * @return 不含虚构父跨度的根上下文
     */
    static Context compatibleRoot(String traceId) {
        return traceId == null ? Context.root() : Context.root().with(LEGACY_TRACE_ID, traceId);
    }

    /** @return 已验证的旧根标识，或 SDK 官方随机生成的非零链路标识 */
    @Override public String generateTraceId() {
        String legacy = Context.current().get(LEGACY_TRACE_ID);
        return legacy == null ? random.generateTraceId() : legacy;
    }

    /** @return 始终由 SDK 官方随机生成器创建的新跨度标识 */
    @Override public String generateSpanId() { return random.generateSpanId(); }
}
