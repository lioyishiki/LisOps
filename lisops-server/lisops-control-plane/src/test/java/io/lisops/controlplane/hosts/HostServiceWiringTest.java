package io.lisops.controlplane.hosts;

import io.lisops.controlplane.audit.service.AuditWriter;
import io.lisops.controlplane.audit.service.HostOperationChangeWriter;
import io.lisops.controlplane.audit.service.impl.AuditWriterImpl;
import io.lisops.controlplane.hosts.dto.HostTypes;
import io.lisops.controlplane.hosts.repository.HostGrantRepository;
import io.lisops.controlplane.hosts.repository.HostGroupRepository;
import io.lisops.controlplane.hosts.repository.HostRepository;
import io.lisops.controlplane.hosts.service.HostGrantService;
import io.lisops.controlplane.hosts.service.HostGroupService;
import io.lisops.controlplane.hosts.service.HostService;
import io.lisops.controlplane.hosts.service.impl.HostGrantServiceImpl;
import io.lisops.controlplane.hosts.service.impl.HostGroupServiceImpl;
import io.lisops.controlplane.hosts.service.impl.HostServiceImpl;
import io.lisops.controlplane.identity.dto.IdentityDtos;
import io.lisops.controlplane.identity.service.SecurityAccess;
import io.lisops.foundation.persistence.id.SnowflakeIds;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.aop.support.AopUtils;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.SimpleTransactionStatus;
import static io.lisops.controlplane.support.TestEntityIds.nextId;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 在无数据库装配中验证接口注入仍保留 Bean 标识和业务事务边界。 */
class HostServiceWiringTest {
    /** 验证三个服务通过接口形成代理，读取和写入仍使用原有事务属性。 */
    @Test
    void interfaceInjectionPreservesBeanNamesAndTransactionalAttributes() {
        var transactions = mock(PlatformTransactionManager.class);
        when(transactions.getTransaction(any())).thenAnswer(invocation -> new SimpleTransactionStatus());
        try (var context = serviceContext(transactions)) {
            HostService hosts = context.getBean(HostService.class);
            HostGroupService groups = context.getBean(HostGroupService.class);
            HostGrantService grants = context.getBean(HostGrantService.class);
            assertThat(context.getBean("hostService")).isSameAs(hosts);
            assertThat(context.getBean("hostGroupService")).isSameAs(groups);
            assertThat(context.getBean("hostGrantService")).isSameAs(grants);
            assertThat(AopUtils.isJdkDynamicProxy(hosts)).isTrue();
            assertThat(AopUtils.isJdkDynamicProxy(groups)).isTrue();
            assertThat(AopUtils.isJdkDynamicProxy(grants)).isTrue();

            hosts.page(new HostTypes.HostFilter(1, 20, "name", "asc", null, null, null));
            groups.list();
            grants.list(nextId());
            groups.delete(nextId(), 0L);
        }
        var definitions = ArgumentCaptor.forClass(TransactionDefinition.class);
        // 四次外部服务调用使用 REQUIRED；删除内部的成功审计必须以 MANDATORY 参与既有事务。
        verify(transactions, times(5)).getTransaction(definitions.capture());
        assertThat(definitions.getAllValues()).extracting(TransactionDefinition::getName)
                .containsExactly(HostServiceImpl.class.getName() + ".page", HostGroupServiceImpl.class.getName() + ".list",
                        HostGrantServiceImpl.class.getName() + ".list", HostGroupServiceImpl.class.getName() + ".delete",
                        AuditWriterImpl.class.getName() + ".event");
        assertThat(definitions.getAllValues()).extracting(TransactionDefinition::isReadOnly)
                .containsExactly(true, true, true, false, false);
        assertThat(definitions.getAllValues()).extracting(TransactionDefinition::getPropagationBehavior)
                .containsExactly(TransactionDefinition.PROPAGATION_REQUIRED, TransactionDefinition.PROPAGATION_REQUIRED,
                        TransactionDefinition.PROPAGATION_REQUIRED, TransactionDefinition.PROPAGATION_REQUIRED,
                        TransactionDefinition.PROPAGATION_MANDATORY);
        verify(transactions, times(5)).commit(any(TransactionStatus.class));
    }

    /**
     * 使用真实服务类和模拟外部依赖建立仅覆盖依赖注入与事务代理的上下文。
     *
     * @param transactions 记录事务属性且不连接数据库的事务管理器
     * @return 已刷新的测试上下文，由调用方负责关闭
     */
    private static AnnotationConfigApplicationContext serviceContext(PlatformTransactionManager transactions) {
        var context = new AnnotationConfigApplicationContext();
        context.register(Transactions.class, HostServiceImpl.class, HostGroupServiceImpl.class, HostGrantServiceImpl.class);
        context.registerBean(SnowflakeIds.class, () -> {
            SnowflakeIds generator = mock(SnowflakeIds.class);
            when(generator.generate()).thenAnswer(invocation -> nextId().value());
            return generator;
        });
        context.registerBean(PlatformTransactionManager.class, () -> transactions);
        context.registerBean(HostRepository.class, () -> mock(HostRepository.class));
        context.registerBean(HostGroupRepository.class, () -> mock(HostGroupRepository.class));
        context.registerBean(HostGrantRepository.class, () -> mock(HostGrantRepository.class));
        context.registerBean(AuditWriter.class, () -> mock(AuditWriterImpl.class));
        context.registerBean(HostOperationChangeWriter.class, () -> mock(HostOperationChangeWriter.class));
        context.registerBean(SecurityAccess.class, () -> {
            SecurityAccess access = mock(SecurityAccess.class);
            when(access.current()).thenReturn(new IdentityDtos.Principal(nextId(), "hosttester", Set.of(), "test-generation"));
            when(access.visibleHostIds()).thenReturn(Set.of());
            return access;
        });
        context.refresh();
        return context;
    }

    /** 使用 Spring 默认接口代理验证实现方法上的事务注解可被发现。 */
    @Configuration(proxyBeanMethods = false)
    @EnableTransactionManagement
    static class Transactions {}
}
