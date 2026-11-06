package io.lisops.controlplane.task;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

import io.lisops.contracts.EntityId;
import io.lisops.contracts.task.TaskStatus;
import io.lisops.controlplane.agents.service.TaskAgentAccess;
import io.lisops.controlplane.identity.service.BackgroundAuthorization;
import io.lisops.controlplane.task.dto.TaskRow;
import io.lisops.controlplane.task.integration.TaskRecoveryGuard;
import io.lisops.controlplane.task.repository.TaskRepository;
import io.lisops.controlplane.task.service.impl.TaskIntentServiceImpl;
import io.lisops.controlplane.task.validation.TaskCommandPolicy;
import java.time.Clock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** 调度占位只在任务已经结束且有可信释放事实时开放，不能混同尚未取得执行槽。 */
class TaskIntentReleaseTest {
    /** 非终态、未释放或待复核均不可开放；四种已确认终态可以开放。 */
    @ParameterizedTest
    @CsvSource({
        "CREATED,true,false,false", "QUEUED,true,false,false",
        "DISPATCHED,true,false,false", "RUNNING,true,false,false",
        "SUCCEEDED,false,false,false", "FAILED,false,false,false",
        "TIMED_OUT,false,false,false", "CANCELLED,false,false,false",
        "SUCCEEDED,true,true,false", "FAILED,true,true,false",
        "TIMED_OUT,true,true,false", "CANCELLED,true,true,false",
        "SUCCEEDED,true,false,true", "FAILED,true,false,true",
        "TIMED_OUT,true,false,true", "CANCELLED,true,false,true"
    })
    void reservationReleaseRequiresConfirmedTerminalTask(TaskStatus status,boolean released,boolean manualReview,boolean expected) {
        var repository=mock(TaskRepository.class);var row=mock(TaskRow.class);var taskId=new EntityId(11);
        when(repository.find(taskId)).thenReturn(row);when(row.status()).thenReturn(status);
        when(row.executionReleased()).thenReturn(released);when(row.requiresManualReview()).thenReturn(manualReview);
        var service=new TaskIntentServiceImpl(repository,mock(TaskRecoveryGuard.class),new TaskCommandPolicy(),
                mock(BackgroundAuthorization.class),mock(TaskAgentAccess.class),Clock.systemUTC());
        assertThat(service.executionReleased(taskId)).isEqualTo(expected);
        verify(repository).find(taskId);verifyNoMoreInteractions(repository);
    }
}
