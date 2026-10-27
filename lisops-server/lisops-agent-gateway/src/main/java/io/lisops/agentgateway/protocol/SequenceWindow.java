package io.lisops.agentgateway.protocol;

/** 维护单连接入站序号，要求首条为 1，随后严格递增以拒绝重放。 */
public final class SequenceWindow {
    private long lastSequence;
    /**
     * 校验并推进已接收序号；重复、倒退或错误首序号均拒绝。
     *
     * @param sequence 当前连接内单调递增的入站序号，首条必须为 1
     * @throws ProtocolFailure 首条序号不为 1，或后续序号重复及倒退
     */
    public void accept(long sequence) {
        if (sequence <= lastSequence || lastSequence == 0 && sequence != 1) throw new ProtocolFailure("SEQUENCE_REPLAY");
        lastSequence = sequence;
    }
}
