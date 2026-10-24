package io.lisops.foundation.http;

import io.lisops.foundation.config.RuntimeProperties;
import java.io.IOException;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class IdentityController {
    private final RuntimeProperties properties;

    public IdentityController(RuntimeProperties properties) { this.properties = properties; }

    @GetMapping("/api/v1/identity")
    public ApiResponse<Identity> identity() {
        return ApiResponse.success(new Identity(properties.role(), properties.instanceId(), "0.1.0-SNAPSHOT"));
    }

    @GetMapping(value = "/openapi.json", produces = MediaType.APPLICATION_JSON_VALUE)
    public byte[] openapi() throws IOException {
        return new ClassPathResource("openapi/foundation-v1.openapi.json").getContentAsByteArray();
    }

    @GetMapping(value = "/openapi/identity-hosts.json", produces = MediaType.APPLICATION_JSON_VALUE)
    public byte[] identityHostsOpenapi() throws IOException {
        return new ClassPathResource("openapi/identity-hosts-v1.openapi.json").getContentAsByteArray();
    }

    public record Identity(String role, String instanceId, String version) {}
}
