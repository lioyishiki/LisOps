package io.lisops.foundation.persistence;

import io.lisops.foundation.http.ApiResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Profile("foundation-test")
@ConditionalOnProperty(prefix = "lisops.database", name = "enabled", havingValue = "true")
public class FoundationPersistenceTestController {
    private final FoundationRecordService service;
    private final SchemaVersionRepository schema;

    public FoundationPersistenceTestController(FoundationRecordService service, SchemaVersionRepository schema) {
        this.service = service;
        this.schema = schema;
    }

    @GetMapping("/foundation/persistence/schema")
    public ApiResponse<String> schemaVersion() { return ApiResponse.success(schema.currentVersion()); }

    @GetMapping("/foundation/persistence/records")
    public ApiResponse<FoundationRecordService.PageResult> page(@RequestParam @Min(1) long page,
            @RequestParam @Min(1) @Max(100) long size, @RequestParam String sort) {
        return ApiResponse.success(service.page(new FoundationRecordService.PageRequest(page, size, sort)));
    }

    @PostMapping("/foundation/persistence/records")
    public ApiResponse<FoundationRecord> insert(@Valid @RequestBody CreateRequest request) {
        return ApiResponse.success(service.insert(request.label()));
    }

    @PutMapping("/foundation/persistence/records")
    public ApiResponse<FoundationRecord> update(@Valid @RequestBody UpdateRequest request) {
        return ApiResponse.success(service.update(new FoundationRecordService.UpdateRequest(
                request.id(), request.label(), request.version())));
    }

    @PostMapping("/foundation/persistence/rollback")
    public void rollback(@Valid @RequestBody RollbackRequest request) {
        service.insertPair(new FoundationRecordService.PairRequest(request.label(), null));
    }

    public record CreateRequest(@NotBlank @Size(max = 128) String label) {}
    public record UpdateRequest(@NotNull Long id, @NotBlank @Size(max = 128) String label, @NotNull @Min(0) Integer version) {}
    public record RollbackRequest(@NotBlank @Size(max = 128) String label) {}
}
