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

/** 仅供基础测试的持久化接口，验证迁移、分页、乐观锁和事务回滚。 */
@RestController
@Profile("foundation-test")
@ConditionalOnProperty(prefix = "lisops.database", name = "enabled", havingValue = "true")
public class FoundationPersistenceTestController {
    private final FoundationRecordService service;
    private final SchemaVersionRepository schema;

    /** 绑定基础记录服务和只读迁移版本仓库。 */
    public FoundationPersistenceTestController(FoundationRecordService service, SchemaVersionRepository schema) {
        this.service = service;
        this.schema = schema;
    }

    /** 读取当前业务元数据记录的数据库版本。 */
    @GetMapping("/foundation/persistence/schema")
    public ApiResponse<String> schemaVersion() { return ApiResponse.success(schema.currentVersion()); }

    /** 对分页参数先做 Bean 约束，再调用排序白名单分页服务。 */
    @GetMapping("/foundation/persistence/records")
    public ApiResponse<FoundationRecordService.PageResult> page(@RequestParam @Min(1) long page,
            @RequestParam @Min(1) @Max(100) long size, @RequestParam String sort) {
        return ApiResponse.success(service.page(new FoundationRecordService.PageRequest(page, size, sort)));
    }

    /** 创建合法基础记录并返回数据库分配的身份。 */
    @PostMapping("/foundation/persistence/records")
    public ApiResponse<FoundationRecord> insert(@Valid @RequestBody CreateRequest request) {
        return ApiResponse.success(service.insert(request.label()));
    }

    /** 按提交的版本执行乐观更新，过期版本返回冲突。 */
    @PutMapping("/foundation/persistence/records")
    public ApiResponse<FoundationRecord> update(@Valid @RequestBody UpdateRequest request) {
        return ApiResponse.success(service.update(new FoundationRecordService.UpdateRequest(
                request.id(), request.label(), request.version())));
    }

    /** 让成对插入中的第二条触发约束失败，用于验证整个事务回滚。 */
    @PostMapping("/foundation/persistence/rollback")
    public void rollback(@Valid @RequestBody RollbackRequest request) {
        service.insertPair(new FoundationRecordService.PairRequest(request.label(), null));
    }

    /** 创建基础持久化夹具的受限非空标签。 */
    public record CreateRequest(@NotBlank @Size(max = 128) String label) {}
    /** 更新基础记录所需的标识、标签和乐观锁版本。 */
    public record UpdateRequest(@NotNull Long id, @NotBlank @Size(max = 128) String label, @NotNull @Min(0) Integer version) {}
    /** 触发成对写入回滚场景的合法第一条标签。 */
    public record RollbackRequest(@NotBlank @Size(max = 128) String label) {}
}
