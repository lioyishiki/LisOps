package io.lisops.controlplane.identity;

import io.lisops.foundation.security.Authenticated;
import io.lisops.foundation.security.PublicAuthentication;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

@Configuration(proxyBeanMethods = false)
public class AuthorizationConfiguration implements WebMvcConfigurer {
    private final AuthorizationInterceptor interceptor;
    public AuthorizationConfiguration(AuthorizationInterceptor interceptor) { this.interceptor = interceptor; }
    @Override public void addInterceptors(InterceptorRegistry registry) { registry.addInterceptor(interceptor).addPathPatterns("/api/v1/**"); }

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
