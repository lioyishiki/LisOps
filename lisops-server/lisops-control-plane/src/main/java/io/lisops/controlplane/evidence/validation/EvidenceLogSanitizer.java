package io.lisops.controlplane.evidence.validation;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.lisops.controlplane.evidence.dto.EvidenceTypes;
import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

/** 平台在归档前再次脱敏，覆盖带引号键、凭据URI与跨行私钥。 */
public final class EvidenceLogSanitizer {
    private static final Pattern BEARER=Pattern.compile("(?i)\\bBearer\\s+[^\\s,;\"']+");
    private static final Pattern ASSIGNMENT=Pattern.compile("(?i)[\"']?\\b(password|passwd|pwd|token|secret|api[_-]?key|access[_-]?key)\\b[\"']?\\s*[:=]\\s*(\"(?:\\\\.|[^\"\\\\])*\"|'(?:\\\\.|[^'\\\\])*'|[^\\s,;}]+)");
    private static final Pattern HEADER=Pattern.compile("(?is)[\"']?\\b(authorization|cookie|connection[_-]?string)\\b[\"']?\\s*[:=].*$");
    private static final Pattern CONNECTION=Pattern.compile("(?i)\\b[a-z][a-z0-9+.-]*://[^\\s/@:]+:[^\\s/@]+@[^\\s]+");
    private static final Pattern PRIVATE_BEGIN=Pattern.compile("-----BEGIN [A-Z ]*PRIVATE KEY-----");
    private static final Pattern PRIVATE_END=Pattern.compile("-----END [A-Z ]*PRIVATE KEY-----");

    /** 禁止实例化每次归档的纯脱敏策略。 */
    private EvidenceLogSanitizer() {}

    /**
     * 只替换日志文本，并在脱敏后重新检查64KiB预算；其他来源保留完整原对象。
     * @param response 已通过关联和字段白名单校验的来源
     * @return 脱敏副本
     * @throws io.lisops.foundation.http.ApiException 日志包含 NUL 字符，或脱敏后的 UTF-8 正文超过 64KiB
     */
    public static EvidenceTypes.Response sanitized(EvidenceTypes.Response response) {
        if (response.evidenceType()!=EvidenceTypes.Type.LOG_WINDOW) return response;
        ObjectNode content=response.content().deepCopy(); boolean privateBlock=false; int bytes=0;
        for (var line:content.withArray("lines")) {
            String original=line.path("text").asText();
            if (original.indexOf('\0')>=0) throw EvidenceResponsePolicy.unavailable("LOG_REDACTION_FAILED");
            privateBlock=privateBlock || PRIVATE_BEGIN.matcher(original).find();
            String safe=privateBlock?"[REDACTED_PRIVATE_KEY]":redact(original);
            if (PRIVATE_END.matcher(original).find()) privateBlock=false;
            bytes+=safe.getBytes(StandardCharsets.UTF_8).length;
            if (bytes>65536) throw EvidenceResponsePolicy.unavailable("LOG_REDACTION_LIMIT_EXCEEDED");
            ((ObjectNode)line).put("text",safe);
        }
        return new EvidenceTypes.Response(response.hostId(),response.agentId(),response.connectionEpoch(),response.correlationId(),response.evidenceType(),
                response.status(),response.reason(),response.collectedAt(),response.receivedAt(),response.source(),response.truncated(),response.quality(),content);
    }

    /**
     * 凭据模式按固定顺序替换，避免后一次处理重新暴露前一次秘密。
     * @param text 单行原文
     * @return 无控制字符的脱敏文本
     */
    private static String redact(String text) {
        String safe=BEARER.matcher(text).replaceAll("Bearer [REDACTED]");
        safe=CONNECTION.matcher(safe).replaceAll("[REDACTED_CONNECTION]");
        safe=ASSIGNMENT.matcher(safe).replaceAll("$1=[REDACTED]");
        safe=HEADER.matcher(safe).replaceAll("$1=[REDACTED]");
        return safe.replaceAll("[\\p{Cntrl}&&[^\\t]]","");
    }
}
