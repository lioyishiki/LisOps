package io.lisops.foundation.health;

import io.lisops.foundation.config.RuntimeProperties;
import jakarta.annotation.PreDestroy;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** 异步维护依赖状态快照，按服务角色区分关键依赖故障和可降级故障。 */
@Component
public class ReadinessState {
    private final Map<String, Callable<Boolean>> probes = new LinkedHashMap<>();
    private final Map<String, String> states = new ConcurrentHashMap<>();
    private final Set<String> probing = ConcurrentHashMap.newKeySet();
    private final Set<String> critical;
    private final ExecutorService executor = Executors.newFixedThreadPool(8, Thread.ofPlatform().daemon().factory());

    /**
     * 收集探测函数并按角色确定关键依赖，初始状态统一为未就绪。
     *
     * @param runtime 当前服务角色、实例和运行边界配置
     * @param dependencies 按名称提供可用性回调的依赖探测集合
     */
    public ReadinessState(RuntimeProperties runtime, List<DependencyProbe> dependencies) {
        dependencies.forEach(dependency -> probes.put(dependency.name(), dependency.available()));
        Set<String> required = new HashSet<>(switch (runtime.role()) {
            case "control-plane" -> Set.of("registry", "redis", "database", "broker");
            case "task-worker" -> Set.of("registry", "database", "broker");
            default -> Set.of("registry", "redis");
        });
        // 告警交付包含路由和回执联合约束，连接可用不代表通知通道满足交付合同。
        if ("control-plane".equals(runtime.role()) && probes.containsKey("alert-delivery")) required.add("alert-delivery");
        critical = Set.copyOf(required);
        probes.keySet().forEach(dependency -> states.put(dependency, "DOWN"));
    }

    /** 定时安排未在执行的依赖探测，避免慢探测堆积重复任务。 */
    @Scheduled(fixedDelay = 1000)
    public void refresh() {
        probes.forEach((dependency, probe) -> {
            if (probing.add(dependency)) executor.submit(() -> probe(dependency, probe));
        });
    }

    /**
     * 把探测结果或异常转为状态，始终释放执行标记并恢复中断语义。
     *
     * @param dependency 依赖状态表中的固定依赖名称
     * @param probe 可能抛出依赖异常的可用性回调
     */
    private void probe(String dependency, Callable<Boolean> probe) {
        try {
            states.put(dependency, probe.call() ? "UP" : "DOWN");
        } catch (Exception dependencyFailure) {
            // 依赖异常统一记为不可用，不能退回成功状态或公开底层堆栈。
            states.put(dependency, "DOWN");
            if (dependencyFailure instanceof InterruptedException) Thread.currentThread().interrupt();
        } finally { probing.remove(dependency); }
    }

    /**
     * 以一致快照聚合状态：关键依赖失败为 DOWN，其它失败为 DEGRADED。
     *
     * @return 关键依赖失败为 DOWN，仅非关键依赖失败为 DEGRADED，全部可用为 UP
     */
    public String status() {
        Map<String, String> snapshot = Map.copyOf(states);
        if (critical.stream().anyMatch(dependency -> !"UP".equals(snapshot.get(dependency)))) return "DOWN";
        return snapshot.containsValue("DOWN") ? "DEGRADED" : "UP";
    }
    /**
     * 返回不可变依赖快照，避免诊断调用修改内部状态。
     *
     * @return 当前已观测依赖状态的不可变快照；未成功探测的依赖保留 DOWN
     */
    public Map<String, String> diagnosticStates() { return Map.copyOf(states); }
    /** 停止依赖探测执行器并中断未完成任务。 */
    @PreDestroy public void close() { executor.shutdownNow(); }
}
