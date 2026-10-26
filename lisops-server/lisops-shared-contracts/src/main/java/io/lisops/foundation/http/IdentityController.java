package io.lisops.foundation.http;

import io.lisops.foundation.config.RuntimeProperties;
import java.io.IOException;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** 公开服务角色、实例版本与已打包的 OpenAPI 契约资源。 */
@RestController
public class IdentityController {
    private final RuntimeProperties properties;

    /** 绑定公开身份响应所需的运行属性。 */
    public IdentityController(RuntimeProperties properties) { this.properties = properties; }

    /** 返回当前实例的公开运行身份，不包含配置地址或凭据。 */
    @GetMapping("/api/v1/identity")
    public ApiResponse<Identity> identity() {
        return ApiResponse.success(new Identity(properties.role(), properties.instanceId(), "0.1.0-SNAPSHOT"));
    }

    /** 读取基础 API 的打包契约，保持文档与发布产物一致。 */
    @GetMapping(value = "/openapi.json", produces = MediaType.APPLICATION_JSON_VALUE)
    public byte[] openapi() throws IOException {
        return new ClassPathResource("openapi/foundation-v1.openapi.json").getContentAsByteArray();
    }

    /** 读取身份、主机及探针业务 API 的打包契约。 */
    @GetMapping(value = "/openapi/identity-hosts.json", produces = MediaType.APPLICATION_JSON_VALUE)
    public byte[] identityHostsOpenapi() throws IOException {
        return new ClassPathResource("openapi/identity-hosts-v1.openapi.json").getContentAsByteArray();
    }

    /** 服务公开身份，仅包含角色、实例标识与版本。 */
    public record Identity(String role, String instanceId, String version) {}
}
