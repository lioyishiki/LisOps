package io.lisops.controlplane.metrics.mapper;

import java.time.Instant;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/** 三个指标持久化映射共享的固定事务设置与数据库时钟，不接受任意 SQL。 */
public interface MetricTransactionMapper {
    /** 将当前指标短事务的锁等待限制为一百毫秒。 */
    @Update("SET LOCAL lock_timeout='100ms'")
    void setLockTimeout();

    /**
     * 每次重新读取数据库执行时刻，供不可逆期限裁决使用。
     * @return 当前数据库时刻
     */
    @Select("SELECT clock_timestamp()")
    Instant databaseNow();
}
