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

@Component
public class ServiceRegistry implements SmartLifecycle {
    private final RuntimeProperties runtime;
    private final NamingService naming;
    private volatile boolean running;
    private volatile boolean stopped = true;
    private volatile boolean lifecycleRunning;
    private boolean closed;
    private volatile String failureCode = "NOT_REGISTERED";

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

    @Override public void start() { stopped = false; lifecycleRunning = true; register(); }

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

    private Instance instance() {
        Instance registration = new Instance();
        registration.setIp(runtime.http().host());
        registration.setPort(runtime.http().port());
        registration.setEphemeral(true);
        registration.setMetadata(Map.of("role", runtime.role(), "instanceId", runtime.instanceId(),
                "version", "0.1.0-SNAPSHOT"));
        return registration;
    }

    public List<Instance> instances(String role) throws NacosException {
        if (!List.of("api-gateway", "control-plane", "agent-gateway", "task-worker").contains(role))
            throw new IllegalArgumentException("role invalid");
        return naming.selectInstances("lisops-" + runtime.environment() + "-" + role, "LISOPS", true);
    }

    private String serviceName() { return "lisops-" + runtime.environment() + "-" + runtime.role(); }
    public boolean available() { return running && "UP".equals(naming.getServerStatus()); }
    public String failureCode() {
        if (available()) return "NONE";
        return failureCode.equals("NONE") ? "GRPC_UNAVAILABLE" : failureCode;
    }
    @Override public boolean isRunning() { return lifecycleRunning; }
    @Override public int getPhase() { return 100; }

    @Override public void stop() { close(); }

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
