package io.lisops.controlplane.hosts;

import io.lisops.foundation.http.ApiResponse;
import io.lisops.foundation.security.RequiresAction;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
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
@RequestMapping("/api/v1/hosts")
public class HostController {
    private final HostService service;

    public HostController(HostService service) { this.service = service; }

    @GetMapping
    @RequiresAction("host:read")
    public ApiResponse<HostTypes.Page<HostTypes.Host>> page(@ModelAttribute HostQuery query) {
        return ApiResponse.success(service.page(query.filter()));
    }

    @GetMapping("/{id}")
    @RequiresAction("host:read")
    public ApiResponse<HostTypes.Host> find(@PathVariable UUID id) { return ApiResponse.success(service.find(id)); }

    @PostMapping
    @RequiresAction("host:write")
    public ApiResponse<HostTypes.Host> create(@Valid @RequestBody HostTypes.HostCreate request) {
        return ApiResponse.success(service.create(request));
    }

    @PutMapping("/{id}")
    @RequiresAction("host:write")
    public ApiResponse<HostTypes.Host> update(@PathVariable UUID id, @Valid @RequestBody HostTypes.HostUpdate request) {
        return ApiResponse.success(service.update(id, request));
    }

    @DeleteMapping("/{id}")
    @RequiresAction("host:write")
    public ApiResponse<Void> delete(@PathVariable UUID id, @RequestParam @Min(0) long version) {
        service.delete(id, version);
        return ApiResponse.success(null);
    }

    @PostMapping("/batch-group")
    @RequiresAction("host:write")
    public ApiResponse<Void> assignGroup(@Valid @RequestBody HostTypes.BatchGroup request) {
        service.assignGroup(request);
        return ApiResponse.success(null);
    }
}
