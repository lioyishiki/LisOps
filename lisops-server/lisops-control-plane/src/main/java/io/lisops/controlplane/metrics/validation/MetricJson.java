package io.lisops.controlplane.metrics.validation;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.lisops.foundation.http.ApiException;
import io.lisops.foundation.http.StrictRequestJson;
import jakarta.validation.Validator;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/** 指标边界保留既有错误码，严格 Jackson 行为与任务、调度共用。 */
@Component
public class MetricJson {
    private final StrictRequestJson decoder;
    /**
     * 注入官方编码与验证，保留现有装配和独立验证入口。
     * @param json 平台编码器
     * @param validator Jakarta约束
     */
    public MetricJson(ObjectMapper json,Validator validator) {decoder=new StrictRequestJson(json,validator);}
    /**
     * 严格读取指标合同，不改变对外错误语义。
     * @param body 有界正文
     * @param type 固定合同
     * @param <T> 合同类型
     * @return 已严格验证的指标请求
     */
    public <T> T read(byte[] body,Class<T> type) {
        try {return decoder.read(body,type);}
        catch(ApiException malformed) {throw new ApiException("METRIC_SCHEMA_INVALID","指标请求不符合严格协议",HttpStatus.BAD_REQUEST);}
    }
}
