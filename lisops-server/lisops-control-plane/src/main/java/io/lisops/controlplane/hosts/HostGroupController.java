package io.lisops.controlplane.hosts;

import io.lisops.foundation.http.ApiResponse;
import io.lisops.foundation.security.RequiresAction;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import java.util.List;
import java.util.UUID;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/host-groups")
public class HostGroupController {
    private final HostGroupService service;

    public HostGroupController(HostGroupService service) { this.service = service; }

    @GetMapping
    @RequiresAction("group:read")
    public ApiResponse<List<HostTypes.Group>> list() { return ApiResponse.success(service.list()); }

    @GetMapping("/{id}")
    @RequiresAction("group:read")
    public ApiResponse<HostTypes.Group> find(@PathVariable UUID id) { return ApiResponse.success(service.find(id)); }

    @GetMapping("/{id}/members")
    @RequiresAction("group:read")
    public ApiResponse<HostTypes.Page<HostTypes.Host>> members(@PathVariable UUID id, @ModelAttribute HostQuery query) {
        return ApiResponse.success(service.members(id, query.filter()));
    }

    @PostMapping
    @RequiresAction("group:write")
    public ApiResponse<HostTypes.Group> create(@Valid @RequestBody HostTypes.GroupCreate request) {
        return ApiResponse.success(service.create(request));
    }

    @PutMapping("/{id}")
    @RequiresAction("group:write")
    public ApiResponse<HostTypes.Group> update(@PathVariable UUID id, @Valid @RequestBody HostTypes.GroupUpdate request) {
        return ApiResponse.success(service.update(id, request));
    }

    @DeleteMapping("/{id}")
    @RequiresAction("group:write")
    public ApiResponse<Void> delete(@PathVariable UUID id, @RequestParam @Min(0) long version) {
        service.delete(id, version);
        return ApiResponse.success(null);
    }
}
