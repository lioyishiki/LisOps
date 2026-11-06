package io.lisops.taskworker.execution.repository;

import io.lisops.taskworker.execution.mapper.TaskInboxMapper;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.aop.support.AopUtils;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.dao.PersistenceExceptionTranslationAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.support.PersistenceExceptionTranslator;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 使用真实仓储与官方异常转换自动配置，防止仅直接构造仓储时漏检代理启动失败。 */
class TaskInboxRepositoryWiringTest {
    private final TaskInboxMapper mapper = mock(TaskInboxMapper.class);
    private final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(PersistenceExceptionTranslationAutoConfiguration.class))
            .withBean(TaskInboxMapper.class, () -> mapper)
            .withBean(PlatformTransactionManager.class, () -> transactions)
            .withBean(TaskInboxRepository.class);

    /** 正式默认配置必须能建立类代理，且调用仍经过仓储事务和实际映射合同。 */
    @Test
    void repositoryStartsWithOfficialClassProxyAndCommitsClaim() {
        var transaction = new SimpleTransactionStatus();
        when(transactions.getTransaction(any())).thenReturn(transaction);
        when(mapper.claim("worker-one")).thenReturn(List.of());
        runner.run(context -> {
            assertThat(context).hasNotFailed().hasSingleBean(TaskInboxRepository.class);
            var repository = context.getBean(TaskInboxRepository.class);
            assertThat(AopUtils.isCglibProxy(repository)).isTrue();
            assertThat(repository.claim("worker-one")).isEmpty();
            verify(mapper).claim("worker-one");
            verify(transactions).commit(transaction);
        });
    }

    /** 不能以关闭代理绕过启动错误；持久化异常仍须回滚并交给官方转换链。 */
    @Test
    void mapperFailureRollsBackAndUsesPersistenceExceptionTranslation() {
        var transaction = new SimpleTransactionStatus();
        var failure = new IllegalStateException("synthetic mapper failure");
        when(transactions.getTransaction(any())).thenReturn(transaction);
        when(mapper.claim("worker-one")).thenThrow(failure);
        runner.withBean(PersistenceExceptionTranslator.class, () -> exception ->
                exception == failure ? new DataIntegrityViolationException("synthetic translated failure", exception) : null)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThatThrownBy(() -> context.getBean(TaskInboxRepository.class).claim("worker-one"))
                            .isInstanceOf(DataIntegrityViolationException.class).hasCause(failure);
                    verify(transactions).rollback(transaction);
                });
    }
}
