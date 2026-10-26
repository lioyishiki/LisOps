package io.lisops.agentgateway.protocol;

public final class SequenceWindow {
    private long lastSequence;
    public void accept(long sequence) {
        if (sequence <= lastSequence || lastSequence == 0 && sequence != 1) throw new ProtocolFailure("SEQUENCE_REPLAY");
        lastSequence = sequence;
    }
}
