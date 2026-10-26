package io.lisops.controlplane.registration;

import io.lisops.foundation.http.ApiResponse;
import io.lisops.foundation.security.RequiresAction;
import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** 提供主机注册凭证签发、分页查询和撤销的授权接口。 */
@RestController
@RequestMapping("/api/v1/hosts/{hostId}/registration-credentials")
public class RegistrationCredentialController {
    private final RegistrationCredentialIssuer issuer;
    private final RegistrationCredentialService credentials;

    /** 注入凭证签发与生命周期管理服务。 */
    public RegistrationCredentialController(RegistrationCredentialIssuer issuer, RegistrationCredentialService credentials) {
        this.issuer = issuer;
        this.credentials = credentials;
    }

    /** 签发一次性注册凭证并禁止响应缓存，明文只在本次响应公开。 */
    @PostMapping
    @RequiresAction("credential:issue")
    public ResponseEntity<ApiResponse<RegistrationCredentialIssuer.IssuedCredential>> issue(@PathVariable UUID hostId,
            @RequestBody(required = false) IssueRequest request) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.success(issuer.issue(hostId)));
    }

    /** 标识凭证签发接口接受的空请求结构。 */
    public record IssueRequest() {}

    /** 返回指定主机的凭证分页元数据，不返回任何明文或摘要。 */
    @GetMapping
    @RequiresAction("credential:read")
    public ApiResponse<RegistrationCredentialRepository.CredentialPage> list(@PathVariable UUID hostId,
            @RequestParam(defaultValue = "1") int page, @RequestParam(defaultValue = "20") int size) {
        return ApiResponse.success(credentials.list(hostId, page, size));
    }

    /** 查询指定主机下的凭证生命周期元数据。 */
    @GetMapping("/{credentialId}")
    @RequiresAction("credential:read")
    public ApiResponse<CredentialMetadata> detail(@PathVariable UUID hostId, @PathVariable UUID credentialId) {
        return ApiResponse.success(credentials.detail(hostId, credentialId));
    }

    /** 撤销指定主机尚可撤销的注册凭证。 */
    @DeleteMapping("/{credentialId}")
    @RequiresAction("credential:revoke")
    public ApiResponse<CredentialMetadata> revoke(@PathVariable UUID hostId, @PathVariable UUID credentialId) {
        return ApiResponse.success(credentials.revoke(hostId, credentialId));
    }
}
