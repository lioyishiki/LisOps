package io.lisops.foundation.registry;

import com.alibaba.nacos.api.NacosFactory;
import com.alibaba.nacos.api.exception.NacosException;
import com.alibaba.nacos.api.naming.NamingService;
import com.alibaba.nacos.api.naming.pojo.Instance;
import io.lisops.foundation.config.RuntimeProperties;
import io.lisops.foundation.integration.DependencyProperties;
import jakarta.annotation.PreDestroy;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.springframework.context.SmartLifecycle;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** 管理 Nacos 注册、健康实例发现及注销，使用定时重试恢复暂时连接故障。 */
@Component
public class ServiceRegistry implements SmartLifecycle {
    private final RuntimeProperties runtime;
    private final NamingService naming;
    private volatile boolean running;
    private volatile boolean stopped = true;
    private volatile boolean lifecycleRunning;
    private boolean closed;
    private volatile String failureCode = "NOT_REGISTERED";

    /**
     * 以外部注入的注册中心身份创建客户端，设置隔离命名空间及请求超时。
     *
     * @param runtime 当前服务角色、实例和运行边界配置
     * @param dependencies 外部依赖地址、身份及有界超时配置
     * @throws NacosException 注册中心客户端创建或服务发现请求失败
     */
    public ServiceRegistry(RuntimeProperties runtime, DependencyProperties dependencies) throws NacosException {
        this.runtime = runtime;
        var server = dependencies.nacos();
        Properties credentials = new Properties();
        credentials.setProperty("serverAddr", server.host() + ":" + server.port());
        credentials.setProperty("username", server.username());
        credentials.setProperty("password", server.password());
        credentials.setProperty("namespace", "public");
        credentials.setProperty("namingRequestTimeout", "1500");
        naming = NacosFactory.createNamingService(credentials);
    }

    /** 启动生命周期并立即尝试注册当前实例。 */
    @Override public void start() { stopped = false; lifecycleRunning = true; register(); }

    /** 仅在需要时重试注册；失败保留固定错误码供就绪诊断。 */
    @Scheduled(fixedDelay = 2000)
    public synchronized void register() {
        if (stopped || (running && "UP".equals(naming.getServerStatus()))) return;
        try {
            naming.registerInstance(serviceName(), "LISOPS", instance());
            running = true;
            failureCode = "NONE";
        } catch (NacosException registrationFailure) {
            running = false;
            failureCode = registrationFailure.getErrCode() == 403 ? "AUTH_REJECTED" : "GRPC_UNAVAILABLE";
        }
    }

    /**
     * 构造当前监听地址和非敏感实例元数据，使用临时注册实例。
     *
     * @return 含当前监听地址、临时实例标志及公开角色版本元数据的注册对象
     */
    private Instance instance() {
        Instance registration = new Instance();
        registration.setIp(runtime.http().host());
        registration.setPort(runtime.http().port());
        registration.setEphemeral(true);
        registration.setMetadata(Map.of("role", runtime.role(), "instanceId", runtime.instanceId(),
                "version", "0.1.0-SNAPSHOT"));
        return registration;
    }

    /**
     * 按允许的服务角色发现当前环境的健康实例，禁止任意服务名查询。
     *
     * @param role 允许的服务角色，用于环境隔离的注册或测试配置
     * @return 当前环境指定角色的健康实例列表，未发现时为空列表
     * @throws NacosException 注册中心客户端创建或服务发现请求失败
     * @throws IllegalArgumentException 请求发现的角色不属于平台允许的四种服务角色
     */
    public List<Instance> instances(String role) throws NacosException {
        if (!List.of("api-gateway", "control-plane", "agent-gateway", "task-worker").contains(role))
            throw new IllegalArgumentException("role invalid");
        return naming.selectInstances("lisops-" + runtime.environment() + "-" + role, "LISOPS", true);
    }

    /**
     * 组合项目、环境及角色生成隔离的注册名称。
     *
     * @return 由项目、环境和角色组成的唯一服务注册名称
     */
    private String serviceName() { return "lisops-" + runtime.environment() + "-" + runtime.role(); }
    /**
     * 同时检查已登记标记和注册中心连接状态。
     *
     * @return 已成功注册且 Nacos 当前报告 UP 时为 true
     */
    public boolean available() { return running && "UP".equals(naming.getServerStatus()); }
    /**
     * 返回稳定注册故障类别，连接中断不会沿用旧成功状态。
     *
     * @return 固定故障类别；可用时为 NONE，连接中断不会沿用旧 NONE
     */
    public String failureCode() {
        if (available()) return "NONE";
        return failureCode.equals("NONE") ? "GRPC_UNAVAILABLE" : failureCode;
    }
    /**
     * 返回 Spring 生命周期状态，区别于实时注册可用性。
     *
     * @return Spring 生命周期是否已启动且尚未停止，不代表实时注册可用
     */
    @Override public boolean isRunning() { return lifecycleRunning; }
    /**
     * 指定注册组件的生命周期顺序，让其在较晚阶段启动。
     *
     * @return 固定生命周期阶段 100，用于约束组件启动与关闭顺序
     */
    @Override public int getPhase() { return 100; }

    /** 委托幂等关闭逻辑执行注销和客户端释放。 */
    @Override public void stop() { close(); }

    /** 只注销一次并始终关闭 Nacos 客户端，清除生命周期及注册状态。 */
    @PreDestroy
    public synchronized void close() {
        if (closed) return;
        closed = true;
        stopped = true;
        lifecycleRunning = false;
        try {
            if (running) naming.deregisterInstance(serviceName(), "LISOPS", runtime.http().host(), runtime.http().port());
        } catch (NacosException shutdownFailure) {
            failureCode = "DEREGISTRATION_FAILED";
        } finally {
            try { naming.shutDown(); }
            catch (NacosException shutdownFailure) { failureCode = "CLIENT_SHUTDOWN_FAILED"; }
            running = false;
        }
    }
}
