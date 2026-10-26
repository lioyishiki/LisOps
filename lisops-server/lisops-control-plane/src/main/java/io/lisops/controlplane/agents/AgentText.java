package io.lisops.controlplane.agents;

import io.lisops.foundation.http.ApiException;
import org.springframework.http.HttpStatus;

final class AgentText {
    private AgentText() {}
    static void requireBounded(String text,int maximumCodePoints) {
        if (text.isBlank() || text.codePointCount(0,text.length())>maximumCodePoints) {
            throw new ApiException("INVALID_ARGUMENT","探针文本字段不符合长度约束",HttpStatus.BAD_REQUEST);
        }
    }
}
