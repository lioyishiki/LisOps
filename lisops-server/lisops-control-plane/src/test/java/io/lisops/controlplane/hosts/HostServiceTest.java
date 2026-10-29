package io.lisops.controlplane.hosts;

import io.lisops.contracts.EntityId;
import io.lisops.controlplane.audit.service.AuditWriter;
import io.lisops.controlplane.audit.service.HostOperationChangeWriter;
import io.lisops.controlplane.hosts.dto.HostTypes;
import io.lisops.controlplane.hosts.repository.HostGrantRepository;
import io.lisops.controlplane.hosts.repository.HostGroupRepository;
import io.lisops.controlplane.hosts.repository.HostRepository;
import io.lisops.controlplane.hosts.service.HostService;
import io.lisops.controlplane.hosts.service.impl.HostServiceImpl;
import io.lisops.controlplane.identity.service.SecurityAccess;
import io.lisops.foundation.http.ApiException;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import static io.lisops.controlplane.support.TestEntityIds.nextId;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** 验证主机业务在越权、缺失或重复成员时先拒绝而不产生写入。 */
class HostServiceTest {
    private final HostRepository hosts = mock(HostRepository.class);
    private final HostGroupRepository groups = mock(HostGroupRepository.class);
    private final HostGrantRepository grants = mock(HostGrantRepository.class);
    private final SecurityAccess access = mock(SecurityAccess.class);
    private final AuditWriter audit = mock(AuditWriter.class);
    private final HostOperationChangeWriter changes = mock(HostOperationChangeWriter.class);
    private final HostService service = new HostServiceImpl(hosts, groups, grants, access, audit, changes, mock(io.lisops.foundation.persistence.id.SnowflakeIds.class));

    /** 验证混有越权主机的批次不会写入任何成员或成功审计。 */
    @Test
    void mixedScopeBatchIsRejectedBeforeAnyMutationOrSuccessAudit() {
        EntityId first = nextId();
        EntityId second = nextId();
        List<EntityId> ids = List.of(first, second);
        when(hosts.lock(ids)).thenReturn(List.of(mock(HostTypes.Host.class), mock(HostTypes.Host.class)));
        doThrow(new ApiException("FORBIDDEN", "权限不足", HttpStatus.FORBIDDEN)).when(access).requireHosts(ids);

        assertThatThrownBy(() -> service.assignGroup(new HostTypes.BatchGroup(List.of(
                new HostTypes.HostVersion(first, 0L), new HostTypes.HostVersion(second, 0L)), null)))
                .isInstanceOf(ApiException.class);

        verify(hosts, never()).assignGroup(any(), any());
        verifyNoInteractions(audit, grants);
    }

    /** 验证重复主机在锁定与仓储访问前即被拒绝。 */
    @Test
    void duplicateBatchIdsAreRejectedBeforeLocks() {
        EntityId hostId = nextId();
        HostTypes.HostVersion host = new HostTypes.HostVersion(hostId, 0L);

        assertThatThrownBy(() -> service.assignGroup(new HostTypes.BatchGroup(List.of(host, host), null)))
                .isInstanceOf(ApiException.class);

        verifyNoInteractions(hosts, groups, grants, audit);
    }

    /** 验证删除或缺失成员导致整批请求停止且不产生写入。 */
    @Test
    void deletedOrMissingBatchMemberPreventsAllWrites() {
        EntityId hostId = nextId();
        when(hosts.lock(List.of(hostId))).thenReturn(List.of());

        assertThatThrownBy(() -> service.assignGroup(new HostTypes.BatchGroup(
                List.of(new HostTypes.HostVersion(hostId, 0L)), null))).isInstanceOf(ApiException.class);

        verify(hosts, never()).assignGroup(any(), any());
        verifyNoInteractions(audit, grants);
    }

    /** 验证主机资源越权时不会调用更新、分组或审计写入。 */
    @Test
    void unauthorizedUpdateDoesNotReachTheMutation() {
        EntityId hostId = nextId();
        doThrow(new ApiException("FORBIDDEN", "权限不足", HttpStatus.FORBIDDEN)).when(access).requireHost(hostId);
        HostTypes.HostUpdate request = new HostTypes.HostUpdate("host-1", "Host 1", "192.0.2.1", "",
                HostTypes.Platform.LINUX, null, 0L);

        assertThatThrownBy(() -> service.update(hostId, request)).isInstanceOf(ApiException.class);

        verify(hosts, never()).update(any(), any());
        verifyNoInteractions(groups, grants, audit);
    }
}
