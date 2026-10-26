package io.lisops.agentgateway.protocol;

/** 仅携带稳定错误码的协议异常，避免把消息正文或凭据暴露给连接对端。 */
public final class ProtocolFailure extends RuntimeException {
    private final String code;
    /**
     * 用固定协议错误码创建异常，不附带原始报文。
     *
     * @param code 允许向调用方公开的稳定业务或协议错误码
     */
    public ProtocolFailure(String code) { super(code); this.code = code; }
    /**
     * 返回可安全用于拒绝统计和关闭原因的协议错误码。
     *
     * @return 可用于固定指标标签和关闭原因的协议错误码
     */
    public String code() { return code; }
}
