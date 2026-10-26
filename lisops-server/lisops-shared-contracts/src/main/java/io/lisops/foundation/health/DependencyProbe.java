package io.lisops.foundation.health;

import java.util.concurrent.Callable;

/** 具名依赖可用性检查，实际调用由就绪状态组件异步调度。 */
public record DependencyProbe(String name, Callable<Boolean> available) {}
