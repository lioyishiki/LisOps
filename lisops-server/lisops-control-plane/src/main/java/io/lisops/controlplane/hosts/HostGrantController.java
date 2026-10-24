package io.lisops.controlplane.hosts;

import io.lisops.foundation.http.ApiResponse;
import io.lisops.foundation.security.RequiresAction;
import jakarta.validation.Valid;
import java.util.List;
import java.util.UUID;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/hosts/{hostId}/grants")
public class HostGrantController {
    private final HostGrantService service;

    public HostGrantController(HostGrantService service) { this.service = service; }

    @GetMapping
    @RequiresAction("host:grant")
    public ApiResponse<List<HostTypes.Grant>> list(@PathVariable UUID hostId) { return ApiResponse.success(service.list(hostId)); }

    @PostMapping
    @RequiresAction("host:grant")
    public ApiResponse<HostTypes.Grant> create(@PathVariable UUID hostId, @Valid @RequestBody HostTypes.GrantCreate request) {
        return ApiResponse.success(service.create(hostId, request));
    }

    @DeleteMapping("/{grantId}")
    @RequiresAction("host:grant")
    public ApiResponse<Void> delete(@PathVariable UUID hostId, @PathVariable UUID grantId) {
        service.delete(hostId, grantId);
        return ApiResponse.success(null);
    }
}
