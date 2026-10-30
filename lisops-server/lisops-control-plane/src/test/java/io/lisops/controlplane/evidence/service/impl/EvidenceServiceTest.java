package io.lisops.controlplane.evidence.service.impl;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.lisops.contracts.EntityId;
import io.lisops.controlplane.evidence.dto.EvidenceTypes;
import io.lisops.controlplane.evidence.dto.StoredEvidence;
import io.lisops.controlplane.evidence.integration.EvidenceGatewayClient;
import io.lisops.controlplane.evidence.integration.EvidenceObjectStore;
import io.lisops.controlplane.evidence.repository.EvidenceRepository;
import io.lisops.controlplane.evidence.service.EvidenceService;
import io.lisops.controlplane.evidence.validation.EvidenceDigest;
import io.lisops.controlplane.evidence.validation.EvidenceResponsePolicy;
import io.lisops.controlplane.identity.dto.IdentityDtos;
import io.lisops.controlplane.identity.service.SecurityAccess;
import io.lisops.foundation.http.ApiException;
import java.io.IOException;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpStatus;
import static io.lisops.controlplane.support.TestEntityIds.nextId;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 用明确mock检查归档次序、完整性、逐读权限和失败可清理边界。 */
class EvidenceServiceTest {
    private final EvidenceRequestAuthorizer authorizer=mock(EvidenceRequestAuthorizer.class);
    private final EvidenceGatewayClient gateway=mock(EvidenceGatewayClient.class);
    private final EvidenceRepository repository=mock(EvidenceRepository.class);
    private final EvidenceObjectStore objects=mock(EvidenceObjectStore.class);
    private final SecurityAccess access=mock(SecurityAccess.class);
    private final ObjectMapper json=new ObjectMapper().registerModule(new io.lisops.foundation.http.EntityIdJsonModule()).findAndRegisterModules();
    private final Instant now=Instant.parse("2026-10-27T00:00:00Z");
    private final EntityId user=nextId(),host=nextId();
    private final AtomicReference<byte[]> uploaded=new AtomicReference<>();
    private EvidenceService service;
    /**
     * 仅配置合成权限和内存对象回读，不连接MinIO或OS。
     * @throws Exception mock存储契约配置失败
     */
    @BeforeEach void setUp() throws Exception {
        when(access.current()).thenReturn(new IdentityDtos.Principal(user,"synthetic-user",Set.of("evidence:read"),"synthetic-generation"));
        when(repository.newIdentity()).thenAnswer(call->nextId());
        doAnswer(call->{ uploaded.set(call.getArgument(1)); return null; }).when(objects).create(anyString(),any(byte[].class));
        when(objects.read(anyString())).thenAnswer(call->uploaded.get());
        doAnswer(call->{ EvidenceResponsePolicy.validate(call.getArgument(0),call.getArgument(1),now); return null; }).when(authorizer).validateResponse(any(),any());
        service=new EvidenceServiceImpl(authorizer,gateway,new EvidenceArchiveService(repository,objects,access,json),new EvidenceReadService(access,repository,objects,json));
    }
    /**
     * 对象完整读回后才能开放索引，七天TTL与完整字节摘要可复算。
     *
     * @throws Exception 配置对象存储替身或序列化、读取合成证据失败
     */
    @Test void privateObjectAndHashCommitPrecedeVisibleReference() throws Exception {
        var metadata=service.freeze(response(),new EvidenceTypes.Window(null,null,1));
        var order=inOrder(repository,objects); order.verify(repository).reserve(any(),any()); order.verify(objects).create(anyString(),any());
        order.verify(objects).read(anyString()); order.verify(repository).ready(metadata.evidenceId());
        assertThat(metadata.expiresAt()).isEqualTo(now.plusSeconds(604800));
        assertThat(metadata.sha256()).isEqualTo(EvidenceDigest.sha256(uploaded.get()));
    }
    /**
     * MinIO失败不能返回引用，也不删除已留下的PG清理意图。
     *
     * @throws Exception 配置对象存储替身或序列化、读取合成证据失败
     */
    @Test void uploadFailureKeepsReservationUnpublished() throws Exception {
        doThrow(new IOException("synthetic transport failure")).when(objects).create(anyString(),any());
        assertThatThrownBy(()->service.freeze(response(),new EvidenceTypes.Window(null,null,1))).isInstanceOf(ApiException.class);
        verify(repository).reserve(any(),any()); verify(repository,never()).ready(any());
    }
    /** 对象成功而PG收尾失败会保留RESERVED，由后台回收而非成功交付。 */
    @Test void metadataCommitFailureNeverReturnsSuccess() {
        doThrow(new DataAccessResourceFailureException("synthetic commit failure")).when(repository).ready(any());
        assertThatThrownBy(()->service.freeze(response(),new EvidenceTypes.Window(null,null,1))).isInstanceOf(DataAccessResourceFailureException.class);
        verify(repository).reserve(any(),any());
    }
    /** 当前权限撤销后不触碰私有对象，即使知道evidenceId。 */
    @Test void revokedPermissionStopsObjectRead() {
        EntityId id=nextId(); doThrow(new ApiException("FORBIDDEN","拒绝",HttpStatus.FORBIDDEN)).when(access).requireAction("evidence:read");
        assertThatThrownBy(()->service.content(id)).isInstanceOf(ApiException.class); verifyNoInteractions(objects,repository);
    }
    /**
     * 存储被篡改或损坏时拒绝内容，而不提供错误证据。
     *
     * @throws Exception 配置对象存储替身或序列化、读取合成证据失败
     */
    @Test void hashMismatchIsRejected() throws Exception {
        var metadata=service.freeze(response(),new EvidenceTypes.Window(null,null,1));
        when(repository.find(metadata.evidenceId())).thenReturn(new StoredEvidence(metadata,"synthetic.json"));
        when(objects.read("synthetic.json")).thenReturn("{}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assertThatThrownBy(()->service.content(metadata.evidenceId())).isInstanceOf(ApiException.class).extracting("code").isEqualTo("EVIDENCE_INTEGRITY_FAILED");
    }
    /**
     * HTTP的data对象保持归档原字节，科学计数和空白不会被二次JSON编码改写。
     *
     * @throws Exception 配置对象存储替身或序列化、读取合成证据失败
     */
    @Test void contentSerializationPreservesFrozenJsonBytes() throws Exception {
        byte[] frozen="{ \"number\":1.000000000000000000001e-9, \"empty\":null }".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        var metadata=new EvidenceTypes.Metadata(nextId(),host,null,0,UUID.randomUUID(),EvidenceTypes.Type.HOST_SUMMARY,"platform-host",
                EvidenceDigest.sha256(frozen),frozen.length,now,now,now.plusSeconds(604800),null,null,false,Set.of("GOOD"));
        when(repository.find(metadata.evidenceId())).thenReturn(new StoredEvidence(metadata,"synthetic.json"));
        when(objects.read("synthetic.json")).thenReturn(frozen);
        assertThat(json.writeValueAsBytes(service.content(metadata.evidenceId()))).containsExactly(frozen);
    }
    /** 对象归档花费时间不能延长自来源接收时刻起算的七天TTL。 */
    @Test void expiryIsAnchoredToOriginalReceivedAt() {
        var original=response(); Instant received=now.minusSeconds(3);
        var source=new EvidenceTypes.Response(host,null,0,UUID.randomUUID(),original.evidenceType(),original.status(),"OK",received,received,
                original.source(),false,original.quality(),original.content());
        var metadata=service.freeze(source,new EvidenceTypes.Window(null,null,1));
        assertThat(metadata.receivedAt()).isEqualTo(received); assertThat(metadata.expiresAt()).isEqualTo(received.plusSeconds(604800));
    }
    /** 迟到/撤权响应在归档前拒绝，finally仍释放本请求配额。 */
    @Test void authorizationRecheckPreventsArchiveAndReleasesQuota() {
        var request=new EvidenceTypes.Request(host,nextId(),3,UUID.randomUUID(),EvidenceTypes.Type.PROCESS_SNAPSHOT,now.plusSeconds(10),
                new EvidenceTypes.Authorization(user,host,"evidence:read","generation",1,"evidence-v1"),Map.of("limit",1,"sampleWindowMs",500));
        var collection=new EvidenceTypes.Collect(EvidenceTypes.Type.PROCESS_SNAPSHOT,null,null,null,1,500);
        when(authorizer.authorize(host,collection)).thenReturn(request);
        var content=json.createObjectNode().put("sampleWindowMs",500).put("cpuNormalization","MACHINE_CAPACITY_PERCENT").put("logicalCores",4);
        content.put("sampleStart",now.minusMillis(500).toString()).put("sampleEnd",now.toString()).putArray("processes");
        when(gateway.collect(request)).thenReturn(new EvidenceTypes.Response(host,request.agentId(),3,request.correlationId(),request.evidenceType(),EvidenceTypes.Status.AVAILABLE,"OK",now,now,"os-process",false,Set.of("GOOD"),content));
        doThrow(new ApiException("FORBIDDEN","拒绝",HttpStatus.FORBIDDEN)).when(authorizer).reauthorize(request);
        assertThatThrownBy(()->service.collect(host,collection)).isInstanceOf(ApiException.class);
        verify(authorizer).release(request); verifyNoInteractions(repository,objects);
    }
    /**
     * 构造平台工具已经读取完毕的合成来源。
     * @return 测试来源
     */
    private EvidenceTypes.Response response() { return new EvidenceTypes.Response(host,null,0,UUID.randomUUID(),EvidenceTypes.Type.HOST_SUMMARY,
            EvidenceTypes.Status.AVAILABLE,"OK",now,now,"platform-host",false,Set.of("GOOD"),json.createObjectNode().put("hostId",host.toString())); }
}
