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

@Service
@ConditionalOnProperty(prefix = "lisops.database", name = "enabled", havingValue = "true")
public class FoundationRecordService {
    private static final Map<String, String> SORT_COLUMNS = Map.of("id", "id", "label", "label");
    private final FoundationRecordMapper mapper;

    public FoundationRecordService(FoundationRecordMapper mapper) { this.mapper = mapper; }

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

    public FoundationRecord insert(String label) {
        FoundationRecord record = new FoundationRecord();
        record.setLabel(label);
        record.setVersion(0);
        mapper.insert(record);
        return record;
    }

    @Transactional
    public void insertPair(PairRequest request) {
        insert(request.firstLabel());
        insert(request.secondLabel());
    }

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

    public record PageRequest(long page, long size, String sort) {}
    public record PageResult(List<FoundationRecord> records, long total, long page, long size) {}
    public record PairRequest(String firstLabel, String secondLabel) {}
    public record UpdateRequest(Long id, String label, Integer version) {}
}
