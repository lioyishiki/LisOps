package io.lisops.agentgateway.protocol;

import java.nio.charset.StandardCharsets;

public final class FrameSizeGuard {
    public static final int MAX_BYTES = 262144;
    private final StringBuilder fragments = new StringBuilder();
    private int bufferedBytes;

    public String append(String fragment, boolean last) {
        int fragmentBytes = fragment.getBytes(StandardCharsets.UTF_8).length;
        if (fragmentBytes > MAX_BYTES - bufferedBytes) throw new ProtocolFailure("FRAME_TOO_LARGE");
        bufferedBytes += fragmentBytes;
        fragments.append(fragment);
        if (!last) return null;
        String complete = fragments.toString();
        clear();
        return complete;
    }

    public void clear() { fragments.setLength(0); bufferedBytes = 0; }
}
