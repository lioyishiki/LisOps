package io.lisops.controlplane.hosts;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.lisops.controlplane.audit.AuditWriter;
import io.lisops.controlplane.identity.SecurityAccess;
import io.lisops.foundation.http.ApiException;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

class HostServiceTest {
    private final HostRepository hosts = mock(HostRepository.class);
    private final HostGroupRepository groups = mock(HostGroupRepository.class);
    private final HostGrantRepository grants = mock(HostGrantRepository.class);
    private final SecurityAccess access = mock(SecurityAccess.class);
    private final AuditWriter audit = mock(AuditWriter.class);
    private final HostService service = new HostService(hosts, groups, grants, access, audit);

    @Test
    void mixedScopeBatchIsRejectedBeforeAnyMutationOrSuccessAudit() {
        UUID first = UUID.randomUUID();
        UUID second = UUID.randomUUID();
        List<UUID> ids = List.of(first, second);
        when(hosts.lock(ids)).thenReturn(List.of(mock(HostTypes.Host.class), mock(HostTypes.Host.class)));
        doThrow(new ApiException("FORBIDDEN", "权限不足", HttpStatus.FORBIDDEN)).when(access).requireHosts(ids);

        assertThatThrownBy(() -> service.assignGroup(new HostTypes.BatchGroup(List.of(
                new HostTypes.HostVersion(first, 0L), new HostTypes.HostVersion(second, 0L)), null)))
                .isInstanceOf(ApiException.class);

        verify(hosts, never()).assignGroup(any(), any());
        verifyNoInteractions(audit, grants);
    }

    @Test
    void duplicateBatchIdsAreRejectedBeforeLocks() {
        UUID hostId = UUID.randomUUID();
        HostTypes.HostVersion host = new HostTypes.HostVersion(hostId, 0L);

        assertThatThrownBy(() -> service.assignGroup(new HostTypes.BatchGroup(List.of(host, host), null)))
                .isInstanceOf(ApiException.class);

        verifyNoInteractions(hosts, groups, grants, audit);
    }

    @Test
    void deletedOrMissingBatchMemberPreventsAllWrites() {
        UUID hostId = UUID.randomUUID();
        when(hosts.lock(List.of(hostId))).thenReturn(List.of());

        assertThatThrownBy(() -> service.assignGroup(new HostTypes.BatchGroup(
                List.of(new HostTypes.HostVersion(hostId, 0L)), null))).isInstanceOf(ApiException.class);

        verify(hosts, never()).assignGroup(any(), any());
        verifyNoInteractions(audit, grants);
    }

    @Test
    void unauthorizedUpdateDoesNotReachTheMutation() {
        UUID hostId = UUID.randomUUID();
        doThrow(new ApiException("FORBIDDEN", "权限不足", HttpStatus.FORBIDDEN)).when(access).requireHost(hostId);
        HostTypes.HostUpdate request = new HostTypes.HostUpdate("host-1", "Host 1", "192.0.2.1", "",
                HostTypes.Platform.LINUX, null, 0L);

        assertThatThrownBy(() -> service.update(hostId, request)).isInstanceOf(ApiException.class);

        verify(hosts, never()).update(any(), any());
        verifyNoInteractions(groups, grants, audit);
    }
}
