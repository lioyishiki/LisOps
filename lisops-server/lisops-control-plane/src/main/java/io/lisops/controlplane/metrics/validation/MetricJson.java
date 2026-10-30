package io.lisops.controlplane.metrics.validation;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.cfg.CoercionAction;
import com.fasterxml.jackson.databind.cfg.CoercionInputShape;
import com.fasterxml.jackson.databind.type.LogicalType;
import io.lisops.foundation.http.ApiException;
import jakarta.validation.Validator;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/** 严格解析跨进程指标 DTO，拒绝额外属性、重复键、标量强制转换和尾随 JSON。 */
@Component
public class MetricJson {
    private final ObjectMapper json;
    private final Validator validator;

    /**
     * 复制平台编码器，避免指标边界改变其他 HTTP 接口行为。
     * @param json 平台模块完备的编码器
     * @param validator Jakarta 约束校验器
     */
    public MetricJson(ObjectMapper json,Validator validator) {
        this.json=json.copy().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES,DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES,
                        DeserializationFeature.FAIL_ON_TRAILING_TOKENS,DeserializationFeature.FAIL_ON_NUMBERS_FOR_ENUMS).disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
                .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS);
        this.json.coercionConfigFor(LogicalType.Textual).setCoercion(CoercionInputShape.Integer,CoercionAction.Fail)
                .setCoercion(CoercionInputShape.Float,CoercionAction.Fail).setCoercion(CoercionInputShape.Boolean,CoercionAction.Fail);
        this.validator=validator;
    }

    /**
     * 严格解码并验证嵌套 DTO，不回显非法正文。
     * @param body 有界 HTTP 正文
     * @param type 固定目标 DTO 类
     * @param <T> 目标类型
     * @return 经过完整结构与约束校验的请求
     * @throws ApiException 正文超限或不符合严格 DTO
     */
    public <T> T read(byte[] body,Class<T> type) {
        if (body.length==0 || body.length>270336) throw rejected();
        try {
            T request=json.readValue(body,type);
            if (request==null || !validator.validate(request).isEmpty()) throw rejected();
            return request;
        } catch (JsonProcessingException invalid) { throw rejected(); }
        catch (java.io.IOException unreadable) { throw rejected(); }
    }

    /**
     * 返回无输入正文的固定拒绝。
     * @return 请求格式错误
     */
    private static ApiException rejected() { return new ApiException("METRIC_SCHEMA_INVALID","指标请求不符合严格协议",HttpStatus.BAD_REQUEST); }
}
