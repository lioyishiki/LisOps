package io.lisops.controlplane.support;

import io.lisops.contracts.EntityId;
import java.util.concurrent.atomic.AtomicLong;

/** 仅为测试夹具提供超过 JavaScript 安全整数范围的唯一实体样本，不参与生产发号。 */
public final class TestEntityIds {
    private static final AtomicLong IDENTITIES=new AtomicLong(9007199254740992L);

    /** 禁止实例化测试夹具入口。 */
    private TestEntityIds() {}

    /**
     * 并发测试分配不同的 bigint 夹具，避免相同样本掩盖身份混淆。
     * @return 大于 JavaScript 安全整数上限的正实体身份
     */
    public static EntityId nextId() { return new EntityId(IDENTITIES.incrementAndGet()); }
}
