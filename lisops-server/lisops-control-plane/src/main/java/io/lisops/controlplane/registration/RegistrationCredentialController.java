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

@RestController
@RequestMapping("/api/v1/hosts/{hostId}/registration-credentials")
public class RegistrationCredentialController {
    private final RegistrationCredentialIssuer issuer;
    private final RegistrationCredentialService credentials;

    public RegistrationCredentialController(RegistrationCredentialIssuer issuer, RegistrationCredentialService credentials) {
        this.issuer = issuer;
        this.credentials = credentials;
    }

    @PostMapping
    @RequiresAction("credential:issue")
    public ResponseEntity<ApiResponse<RegistrationCredentialIssuer.IssuedCredential>> issue(@PathVariable UUID hostId,
            @RequestBody(required = false) IssueRequest request) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.success(issuer.issue(hostId)));
    }

    public record IssueRequest() {}

    @GetMapping
    @RequiresAction("credential:read")
    public ApiResponse<RegistrationCredentialRepository.CredentialPage> list(@PathVariable UUID hostId,
            @RequestParam(defaultValue = "1") int page, @RequestParam(defaultValue = "20") int size) {
        return ApiResponse.success(credentials.list(hostId, page, size));
    }

    @GetMapping("/{credentialId}")
    @RequiresAction("credential:read")
    public ApiResponse<CredentialMetadata> detail(@PathVariable UUID hostId, @PathVariable UUID credentialId) {
        return ApiResponse.success(credentials.detail(hostId, credentialId));
    }

    @DeleteMapping("/{credentialId}")
    @RequiresAction("credential:revoke")
    public ApiResponse<CredentialMetadata> revoke(@PathVariable UUID hostId, @PathVariable UUID credentialId) {
        return ApiResponse.success(credentials.revoke(hostId, credentialId));
    }
}
