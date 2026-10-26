package io.lisops.agentgateway.http;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.lisops.agentgateway.auth.AgentControlClient;
import io.lisops.foundation.http.ApiException;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public final class AgentRegistrationController {
    private static final Set<String> FIELDS = Set.of("hostId", "bootstrapToken", "name", "platform", "capabilities");
    private final ObjectMapper strictJson = new ObjectMapper(JsonFactory.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build());
    private final AgentControlClient control;
    public AgentRegistrationController(AgentControlClient control) { this.control = control; }

    @PostMapping(value = "/agent/v1/register", consumes = "application/json", produces = "application/json")
    public JsonNode register(HttpServletRequest request) throws IOException {
        byte[] content = request.getInputStream().readNBytes(16385);
        if (content.length > 16384) throw invalid();
        try (var parser = strictJson.createParser(content)) {
            JsonNode registration = strictJson.readTree(parser);
            if (registration == null || !registration.isObject() || registration.size() != FIELDS.size() || parser.nextToken() != null) throw invalid();
            for (String field : FIELDS) if (!registration.has(field)) throw invalid();
            return control.registration(registration);
        } catch (com.fasterxml.jackson.core.JsonProcessingException malformed) { throw invalid(); }
    }
    private static ApiException invalid() { return new ApiException("INVALID_ARGUMENT", "注册请求参数不符合约束", HttpStatus.BAD_REQUEST); }
}
