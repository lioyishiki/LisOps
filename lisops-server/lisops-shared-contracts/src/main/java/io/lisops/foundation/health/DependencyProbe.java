package io.lisops.foundation.health;

import java.util.concurrent.Callable;

/**
 * 具名依赖可用性检查，实际调用由就绪状态组件异步调度。
 *
 * @param name 就绪快照中的固定依赖名称
 * @param available 执行时返回依赖是否可用的探测函数
 */
public record DependencyProbe(String name, Callable<Boolean> available) {}
