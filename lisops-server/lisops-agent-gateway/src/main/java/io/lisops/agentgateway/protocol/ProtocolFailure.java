package io.lisops.agentgateway.protocol;

public final class ProtocolFailure extends RuntimeException {
    private final String code;
    public ProtocolFailure(String code) { super(code); this.code = code; }
    public String code() { return code; }
}
