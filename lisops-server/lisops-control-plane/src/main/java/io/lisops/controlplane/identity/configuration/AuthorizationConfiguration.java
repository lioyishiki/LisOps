package io.lisops.controlplane.identity.configuration;

import io.lisops.controlplane.identity.controller.AuthenticationController;
import io.lisops.controlplane.identity.integration.AuthorizationInterceptor;
import io.lisops.controlplane.identity.validation.IdentityActions;
import io.lisops.foundation.security.Authenticated;
import io.lisops.foundation.security.PublicAuthentication;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/** 注册授权拦截器，并在启动时拒绝缺少明确权限声明的业务接口。 */
@Configuration(proxyBeanMethods = false)
public class AuthorizationConfiguration implements WebMvcConfigurer {
    private final AuthorizationInterceptor interceptor;
    /**
     * 注入统一授权拦截器，供 MVC 注册及启动检查使用。
     *
     * @param interceptor 所有业务 MVC 路由共用的授权拦截器
     */
    public AuthorizationConfiguration(AuthorizationInterceptor interceptor) { this.interceptor = interceptor; }
    /**
     * 将统一授权拦截器注册到 Spring MVC 请求链。
     *
     * @param registry Spring MVC 拦截器注册入口
     */
    @Override public void addInterceptors(InterceptorRegistry registry) { registry.addInterceptor(interceptor); }

    /**
     * 启动时逐业务路由校验明确权限声明，遗漏声明直接阻止启动。
     *
     * @param routes 需要在启动时检查权限声明的 MVC 路由映射
     * @return 应用单例完成初始化后执行的路由权限声明检查器
     */
    @Bean
    public SmartInitializingSingleton verifyPermissionDeclarations(@Qualifier("requestMappingHandlerMapping") RequestMappingHandlerMapping routes) {
        return () -> routes.getHandlerMethods().forEach((mapping, method) -> {
            boolean business = mapping.getPatternValues().stream().anyMatch(path -> path.startsWith("/api/v1/") && !path.equals("/api/v1/identity"));
            if (!business) return;
            var action = AuthorizationInterceptor.permission(method);
            if (action != null && IdentityActions.ALL.contains(action.value())) return;
            if (method.getBeanType().equals(AuthenticationController.class)
                    && (method.hasMethodAnnotation(Authenticated.class) || method.hasMethodAnnotation(PublicAuthentication.class))) return;
            throw new IllegalStateException("Business API requires an explicit known action permission");
        });
    }
}
