package io.lisops.controlplane.agents.validation;

import io.lisops.foundation.http.ApiException;
import org.springframework.http.HttpStatus;

/** 按 Unicode 码点校验探针文本，保持服务端与协议长度语义一致。 */
public final class AgentText {
    /** 禁止实例化只提供静态规则与类型定义的工具容器。 */
    private AgentText() {}
    /**
     * 拒绝空白文本，并按 Unicode 码点限制长度，避免代理对字符被重复计数。
     *
     * @param text 需要拒绝空白并按码点限制长度的文本
     * @param maximumCodePoints 允许的最大 Unicode 码点数
     * @throws ApiException 文本为空白或超过允许的 Unicode 码点数
     */
    public static void requireBounded(String text,int maximumCodePoints) {
        if (text.isBlank() || text.codePointCount(0,text.length())>maximumCodePoints) {
            throw new ApiException("INVALID_ARGUMENT","探针文本字段不符合长度约束",HttpStatus.BAD_REQUEST);
        }
    }
}
