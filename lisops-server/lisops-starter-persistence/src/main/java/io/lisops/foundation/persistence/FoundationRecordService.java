package io.lisops.foundation.persistence;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import io.lisops.foundation.http.ApiException;
import io.lisops.contracts.EntityId;
import io.lisops.foundation.persistence.id.SnowflakeIds;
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
    private final SnowflakeIds ids;

    /**
     * 绑定基础记录映射器，复用项目统一参数化持久化能力。
     *
     * @param mapper 执行参数化基础记录 CRUD 的 MyBatis 映射器
     * @param ids 由数据库租约协调的统一实体雪花发号器
     */
    public FoundationRecordService(FoundationRecordMapper mapper, SnowflakeIds ids) { this.mapper = mapper; this.ids = ids; }

    /**
     * 只允许白名单排序与最多一百条分页，同值排序追加标识以保持稳定顺序。
     *
     * @param request 从一开始的页号、最多一百条页大小及白名单排序键
     * @return 稳定排序后的当前页记录及总数，无匹配结果时记录列表为空
     * @throws ApiException 页号、页大小或排序键不满足白名单分页约束
     */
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

    /**
     * 分配雪花主键并初始化版本为零，保存后返回实体。
     *
     * @param label 需要持久化的基础记录标签
     * @return 写入前已分配雪花标识的记录，初始版本为零
     */
    public FoundationRecord insert(String label) {
        FoundationRecord record = new FoundationRecord();
        record.setId(new EntityId(ids.generate()));
        record.setLabel(label);
        record.setVersion(0);
        mapper.insert(record);
        return record;
    }

    /**
     * 在同一事务内连续插入两条记录，任一失败必须整体回滚。
     *
     * @param request 同一事务内需要成对插入的两个标签
     */
    @Transactional
    public void insertPair(PairRequest request) {
        insert(request.firstLabel());
        insert(request.secondLabel());
    }

    /**
     * 以指定记录版本更新，未命中恰好一条时返回并发冲突。
     *
     * @param request 带目标记录标识、标签及原版本的乐观更新请求
     * @return 更新命中后的记录实体，版本由乐观锁插件推进
     * @throws ApiException 按记录主键及提交版本未恰好更新一条记录
     */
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

    /**
     * 基础记录的页号、页大小和白名单排序键。
     *
     * @param page 从 1 开始的页号
     * @param size 每页记录数，业务分页允许 1 到 100
     * @param sort 只允许白名单字段的基础记录排序键
     */
    public record PageRequest(long page, long size, String sort) {}
    /**
     * 包含记录、总数和实际分页参数的基础记录分页响应。
     *
     * @param records 当前页实际查询得到的基础记录列表，可为空列表
     * @param total 满足当前查询条件的记录总数
     * @param page 从 1 开始的页号
     * @param size 每页记录数，业务分页允许 1 到 100
     */
    public record PageResult(List<FoundationRecord> records, long total, long page, long size) {}
    /**
     * 同一事务中成对插入的两个标签，用于验证全部提交或全部回滚。
     *
     * @param firstLabel 同一事务内第一条基础记录的标签
     * @param secondLabel 同一事务内第二条基础记录的标签，约束失败将回滚两次写入
     */
    public record PairRequest(String firstLabel, String secondLabel) {}
    /**
     * 更新基础记录所需的标识、标签和乐观锁版本。
     *
     * @param id 需要按主键定位的已有基础记录标识
     * @param label 需要持久化的基础记录标签
     * @param version 需要与数据库当前值匹配的乐观锁版本
     */
    public record UpdateRequest(EntityId id, String label, Integer version) {}
}
