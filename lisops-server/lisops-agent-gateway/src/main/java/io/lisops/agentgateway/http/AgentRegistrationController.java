package io.lisops.agentgateway.http;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.lisops.agentgateway.auth.AgentControlClient;
import io.lisops.contracts.EntityId;
import io.lisops.foundation.http.ApiException;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/** 提供探针 HTTPS 注册入口，先限长和严格解析再转交控制面注册。 */
@RestController
public final class AgentRegistrationController {
    private static final Set<String> FIELDS = Set.of("hostId", "bootstrapToken", "name", "platform", "capabilities");
    private final ObjectMapper strictJson = new ObjectMapper(JsonFactory.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build());
    private final AgentControlClient control;
    /**
     * 绑定控制面客户端，注册凭据的消费与持久化由控制面负责。
     *
     * @param control 调用控制面探针内部身份及连接接口的客户端
     */
    public AgentRegistrationController(AgentControlClient control) { this.control = control; }

    /**
     * 最多读取注册大小上限加一字节，拒绝重复、缺失、额外字段及尾随文档。
     *
     * @param request 需要由当前边界验证的原始 Servlet 请求
     * @return 控制面返回的本次注册身份 JSON，不能缓存或重复展示凭据
     * @throws IOException 网络、请求正文或受控资源读取失败
     * @throws ApiException 注册正文超限、字段集合不匹配、重复键或 JSON 格式不合法
     */
    @PostMapping(value = "/agent/v1/register", consumes = "application/json", produces = "application/json")
    public JsonNode register(HttpServletRequest request) throws IOException {
        byte[] content = request.getInputStream().readNBytes(16385);
        if (content.length > 16384) throw invalid();
        try (var parser = strictJson.createParser(content)) {
            JsonNode registration = strictJson.readTree(parser);
            if (registration == null || !registration.isObject() || registration.size() != FIELDS.size() || parser.nextToken() != null) throw invalid();
            for (String field : FIELDS) if (!registration.has(field)) throw invalid();
            if (!registration.path("hostId").isTextual()) throw invalid();
            EntityId.parse(registration.path("hostId").textValue());
            return control.registration(registration);
        } catch (com.fasterxml.jackson.core.JsonProcessingException | IllegalArgumentException malformed) { throw invalid(); }
    }
    /**
     * 创建稳定注册参数错误，不回显一次性令牌或原始载荷。
     *
     * @return 固定 INVALID_ARGUMENT 参数异常，尚未抛出
     */
    private static ApiException invalid() { return new ApiException("INVALID_ARGUMENT", "注册请求参数不符合约束", HttpStatus.BAD_REQUEST); }
}
