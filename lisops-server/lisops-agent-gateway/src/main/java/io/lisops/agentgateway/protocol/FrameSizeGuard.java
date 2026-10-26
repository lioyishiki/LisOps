package io.lisops.agentgateway.protocol;

import java.nio.charset.StandardCharsets;

/** 以 UTF-8 累计字节数约束完整文本消息，防止分片绕过 256 KiB 限制。 */
public final class FrameSizeGuard {
    public static final int MAX_BYTES = 262144;
    private final StringBuilder fragments = new StringBuilder();
    private int bufferedBytes;

    /** 累积当前分片；未结束时返回空值，结束时返回完整消息并重置缓冲。 */
    public String append(String fragment, boolean last) {
        int fragmentBytes = fragment.getBytes(StandardCharsets.UTF_8).length;
        // 先减去已用字节再比较，既约束分片聚合大小，也避免先相加造成计数溢出。
        if (fragmentBytes > MAX_BYTES - bufferedBytes) throw new ProtocolFailure("FRAME_TOO_LARGE");
        bufferedBytes += fragmentBytes;
        fragments.append(fragment);
        if (!last) return null;
        String complete = fragments.toString();
        clear();
        return complete;
    }

    /** 清空分片和累计字节数，供消息完成或连接释放时回收内存。 */
    public void clear() { fragments.setLength(0); bufferedBytes = 0; }
}
