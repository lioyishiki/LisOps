package io.lisops.agentgateway.protocol;

import io.lisops.foundation.security.SecuritySecrets;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/** 保存单连接最近 1024 个消息摘要，区分消息重放与标识冲突。 */
public final class MessageDeduplicator {
    private final Map<String, String> digests = new LinkedHashMap<>();
    /**
     * 记录消息标识及正文摘要；重复标识直接拒绝，超出窗口后淘汰最早记录。
     *
     * @param messageId 当前协议消息或待响应请求的唯一标识
     * @param serialized 需要严格解析或计算消息摘要的 JSON 原文
     * @throws ProtocolFailure 同一标识已在窗口内出现；相同正文为重放，不同正文为冲突
     */
    public void accept(String messageId, String serialized) {
        String digest = SecuritySecrets.sha256(serialized.getBytes(StandardCharsets.UTF_8));
        String previous = digests.putIfAbsent(messageId, digest);
        if (previous != null) throw new ProtocolFailure(previous.equals(digest) ? "MESSAGE_REPLAY" : "MESSAGE_CONFLICT");
        if (digests.size() > 1024) digests.remove(digests.keySet().iterator().next());
    }
}
