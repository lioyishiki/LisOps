package io.lisops.foundation.persistence;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import io.lisops.foundation.http.ApiException;
import java.util.List;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 实现基础记录的稳定分页、事务写入和乐观更新，供持久化链路验证。 */
@Service
@ConditionalOnProperty(prefix = "lisops.database", name = "enabled", havingValue = "true")
public class FoundationRecordService {
    private static final Map<String, String> SORT_COLUMNS = Map.of("id", "id", "label", "label");
    private final FoundationRecordMapper mapper;

    /** 绑定基础记录映射器，复用项目统一参数化持久化能力。 */
    public FoundationRecordService(FoundationRecordMapper mapper) { this.mapper = mapper; }

    /** 只允许白名单排序与最多一百条分页，同值排序追加标识以保持稳定顺序。 */
    public PageResult page(PageRequest request) {
        String column = SORT_COLUMNS.get(request.sort());
        if (column == null || request.page() < 1 || request.size() < 1 || request.size() > 100) {
            throw new ApiException("INVALID_ARGUMENT", "分页或排序参数错误", HttpStatus.BAD_REQUEST);
        }
        QueryWrapper<FoundationRecord> query = new QueryWrapper<>();
        query.orderByAsc(column);
        if (!column.equals("id")) query.orderByAsc("id");
        Page<FoundationRecord> selected = mapper.selectPage(new Page<>(request.page(), request.size()), query);
        return new PageResult(selected.getRecords(), selected.getTotal(), selected.getCurrent(), selected.getSize());
    }

    /** 初始化版本为零并保存记录，返回数据库回填后的实体。 */
    public FoundationRecord insert(String label) {
        FoundationRecord record = new FoundationRecord();
        record.setLabel(label);
        record.setVersion(0);
        mapper.insert(record);
        return record;
    }

    /** 在同一事务内连续插入两条记录，任一失败必须整体回滚。 */
    @Transactional
    public void insertPair(PairRequest request) {
        insert(request.firstLabel());
        insert(request.secondLabel());
    }

    /** 以指定记录版本更新，未命中恰好一条时返回并发冲突。 */
    public FoundationRecord update(UpdateRequest request) {
        FoundationRecord record = new FoundationRecord();
        record.setId(request.id());
        record.setLabel(request.label());
        record.setVersion(request.version());
        if (mapper.updateById(record) != 1) {
            throw new ApiException("CONFLICT", "数据版本冲突", HttpStatus.CONFLICT);
        }
        return record;
    }

    /** 基础记录的页号、页大小和白名单排序键。 */
    public record PageRequest(long page, long size, String sort) {}
    /** 包含记录、总数和实际分页参数的基础记录分页响应。 */
    public record PageResult(List<FoundationRecord> records, long total, long page, long size) {}
    /** 同一事务中成对插入的两个标签，用于验证全部提交或全部回滚。 */
    public record PairRequest(String firstLabel, String secondLabel) {}
    /** 更新基础记录所需的标识、标签和乐观锁版本。 */
    public record UpdateRequest(Long id, String label, Integer version) {}
}
