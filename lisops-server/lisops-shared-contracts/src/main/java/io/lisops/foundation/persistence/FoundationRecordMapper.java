package io.lisops.foundation.persistence;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;

/** 复用 MyBatis-Plus 的参数化基础记录 CRUD，表与版本映射由实体注解定义。 */
public interface FoundationRecordMapper extends BaseMapper<FoundationRecord> {}
