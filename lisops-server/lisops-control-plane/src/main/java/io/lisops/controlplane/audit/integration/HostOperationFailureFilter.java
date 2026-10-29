package io.lisops.controlplane.audit.integration;

import io.lisops.contracts.EntityId;
import io.lisops.controlplane.audit.dto.AuditTypes;
import io.lisops.controlplane.audit.service.HostOperationChangeWriter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.ContentCachingRequestWrapper;

/** 在业务回滚及统一错误响应之后保存失败事实，不能将拒绝记录混作成功变更。 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE+40)
public final class HostOperationFailureFilter extends OncePerRequestFilter {
    private static final Logger LOG=LoggerFactory.getLogger(HostOperationFailureFilter.class);
    private final HostOperationFailureTargets targets;
    private final HostOperationChangeWriter changes;

    /**
     * 注入有限路由识别和独立失败事务。
     * @param targets 实际写入目标解析器
     * @param changes 失败事实写入器
     */
    public HostOperationFailureFilter(HostOperationFailureTargets targets,HostOperationChangeWriter changes) {
        this.targets=targets; this.changes=changes;
    }

    /**
     * 仅包装明确写路由，响应失败时使用请求内已经核验的主体记录实际尝试。
     * @param request 浏览器安全边界通过后的请求
     * @param response MVC统一错误响应
     * @param chain 原有控制器与事务执行链
     * @throws ServletException 下游请求执行失败
     * @throws IOException 原有请求或响应传输失败
     */
    @Override protected void doFilterInternal(HttpServletRequest request,HttpServletResponse response,FilterChain chain)
            throws ServletException,IOException {
        if (!targets.applies(request)) { chain.doFilter(request,response); return; }
        var cached=new ContentCachingRequestWrapper(request,65536);
        chain.doFilter(cached,response);
        if (response.getStatus()>=400) recordFailure(cached,response.getStatus());
    }

    /**
     * 没有经过认证的主体不允许伪造变更；存储故障明确记录固定事件等待运维处置。
     * @param request 失败的有界写请求
     * @param status 最终HTTP错误状态
     */
    private void recordFailure(ContentCachingRequestWrapper request,int status) {
        if (!(request.getAttribute("lisops.auditActor") instanceof EntityId actor)) return;
        try {
            var target=targets.target(request);
            String outcome=Set.of(401,403).contains(status)?"DENIED":"FAILURE";
            for (EntityId host:target.hosts()) changes.failed(new AuditTypes.FailedChange(actor,host,target.action(),outcome));
        } catch (DataAccessException | IOException unavailable) {
            // 原请求已失败，二次审计故障不能覆盖其状态，也不能写出可能含秘密的异常原文。
            LOG.error("event=host_change_failure_audit_unavailable actorId={}",actor);
        }
    }
}
