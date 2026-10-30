package io.lisops.foundation.persistence.id;

import java.time.Duration;
import java.util.UUID;
import javax.sql.DataSource;
import me.ahoo.cosid.IdConverter;
import me.ahoo.cosid.IdGenerator;
import me.ahoo.cosid.converter.ToStringIdConverter;
import me.ahoo.cosid.jdbc.JdbcMachineLeaseStore;
import me.ahoo.cosid.machine.DefaultClockBackwardsSynchronizer;
import me.ahoo.cosid.machine.DefaultMachineIdGuarder;
import me.ahoo.cosid.machine.InMemoryMachineStateStorage;
import me.ahoo.cosid.machine.InstanceId;
import me.ahoo.cosid.machine.lease.LeaseStoreMachineIdDistributor;
import me.ahoo.cosid.snowflake.ClockSyncSnowflakeId;
import me.ahoo.cosid.snowflake.LeasedSnowflakeId;
import me.ahoo.cosid.snowflake.MillisecondSnowflakeId;

/** 组合 CosId 官方发号与 PostgreSQL 节点租约；失租时拒绝新增实体。 */
public final class SnowflakeIds implements IdGenerator, AutoCloseable {
    public static final long EPOCH = 1735689600000L;
    private static final String NAMESPACE = "lisops-entity-id-v1";
    private static final Duration LEASE_DURATION = Duration.ofMinutes(3);
    private final InstanceId instance = InstanceId.of(UUID.randomUUID().toString(), false);
    private final LeaseStoreMachineIdDistributor distributor;
    private final DefaultMachineIdGuarder guarder;
    private final LeasedSnowflakeId generator;
    private boolean closed;

    /**
     * 使用已迁移的业务 schema 创建进程专属节点，不信任本机猜测的 worker 编号。
     *
     * @param dataSource 具有 cosid_machine 读写权限的受限业务数据源
     * @throws RuntimeException 数据库不可达、节点耗尽或主机时钟不满足租约要求
     */
    public SnowflakeIds(DataSource dataSource) {
        var synchronizer = new DefaultClockBackwardsSynchronizer(1, 500);
        distributor = new LeaseStoreMachineIdDistributor(new JdbcMachineLeaseStore(dataSource, Duration.ofSeconds(2)),
                new InMemoryMachineStateStorage(), synchronizer);
        long acquiredAt = System.currentTimeMillis();
        // 发号布局使用十位节点；分配只开放低九位，迁移专用节点不会被运行实例占用。
        var state = distributor.distribute(NAMESPACE, 9, instance, LEASE_DURATION);
        guarder = new DefaultMachineIdGuarder(distributor, Duration.ofSeconds(30), Duration.ofSeconds(30),
                LEASE_DURATION, Duration.ZERO);
        try {
            guarder.register(NAMESPACE, instance, acquiredAt);
            var snowflake = new MillisecondSnowflakeId(EPOCH, 41, 10, 12, state.getMachineId());
            generator = new LeasedSnowflakeId(new ClockSyncSnowflakeId(snowflake, synchronizer),
                    guarder.getLease(NAMESPACE, instance));
            guarder.start();
        } catch (RuntimeException failure) {
            guarder.stop();
            try { distributor.revert(NAMESPACE, instance); }
            catch (RuntimeException releaseFailure) { failure.addSuppressed(releaseFailure); }
            throw failure;
        }
    }

    /**
     * 返回正有符号 bigint 雪花值，算法和每次调用的失租检查均由官方实现负责。
     *
     * @return 时间、节点与序列组成的实体主键
     * @throws RuntimeException 租约失效、服务已关闭或时钟回退超过允许范围
     */
    @Override public synchronized long generate() { return generator.generate(); }

    /**
     * 固定十进制字符串投影，避免默认进制转换与浏览器整数精度丢失。
     *
     * @return CosId 官方无补零十进制转换器
     */
    @Override public IdConverter idConverter() { return ToStringIdConverter.INSTANCE; }

    /**
     * 等待进行中的发号调用结束，先禁止发号，再停止续租并归还数据库节点。
     *
     * @throws RuntimeException 归还租约失败；本地生成器仍保持永久禁用
     */
    @Override public synchronized void close() {
        if (closed) return;
        closed = true;
        generator.getLease().markReleased();
        try { guarder.stop(); }
        finally { distributor.revert(NAMESPACE, instance); }
    }
}
