package io.lisops.controlplane.metrics.service.impl;

import io.lisops.contracts.EntityId;
import io.lisops.controlplane.metrics.integration.VmMetricsClient;
import io.lisops.controlplane.metrics.repository.MetricReceiptRepository;
import io.lisops.controlplane.metrics.service.MetricIngestionService;
import io.lisops.controlplane.metrics.validation.MetricPointIdentity;
import io.lisops.foundation.http.ApiException;
import io.lisops.foundation.metrics.MetricTypes;
import java.io.IOException;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.TransactionSystemException;
import static io.lisops.controlplane.support.TestEntityIds.nextId;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** 单元测试只验证混批裁决编排，真实 VM 原点确认由独立 PG/VM 集成覆盖。 */
class MetricIngestionServiceTest {
    private static final Instant NOW=Instant.parse("2026-10-27T04:00:00Z");

    /** 业务非法点逐点拒绝，不能阻止合法已确认点重放其真实持久终态。 */
    @Test void rejectsBusinessInvalidPointsWithoutRejectingConfirmedReplayInSameBatch() {
        var identities=mock(MetricIdentityGuard.class);
        var receipts=mock(MetricReceiptRepository.class);
        var vm=mock(VmMetricsClient.class);
        var origins=mock(MetricOriginVerifier.class);
        var service=new MetricIngestionServiceImpl(identities,receipts,vm,origins);
        Instant now=Instant.parse("2026-10-27T04:00:00Z");
        when(receipts.databaseNow()).thenReturn(now);
        var confirmed=mock(MetricReceiptRepository.Receipt.class);
        when(confirmed.status()).thenReturn("CONFIRMED");
        when(confirmed.reason()).thenReturn("CONFIRMED");
        var unknown=sample("lisops_not_in_catalog_v1",25,now);
        var valid=sample("lisops_host_cpu_utilization_percent_v1",25,now);
        var outside=sample("lisops_host_cpu_utilization_percent_v1",101,now);
        var request=new MetricTypes.Ingest(nextId(),nextId(),1,"fixture","fixture",1,"a".repeat(43),List.of(unknown,valid,outside));
        stubReservations(receipts,Map.of(valid.sampleId(),confirmed),Map.of());

        var acknowledgement=service.ingest(request);

        assertThat(acknowledgement.points()).extracting(MetricTypes.PointAck::sampleId)
                .containsExactly(unknown.sampleId(),valid.sampleId(),outside.sampleId());
        assertThat(acknowledgement.points()).extracting(MetricTypes.PointAck::status)
                .containsExactly(MetricTypes.AckStatus.REJECTED,MetricTypes.AckStatus.STORED,MetricTypes.AckStatus.REJECTED);
        verify(receipts,times(1)).reserveBatch(argThat(reservations->reservations.size()==1 && reservations.getFirst().sampleId().equals(valid.sampleId())));
        verify(receipts).auditInput(eq(request.agentId()),eq(unknown.sampleId()),eq("METRIC_INPUT_INVALID"));
        verify(receipts).auditInput(eq(request.agentId()),eq(outside.sampleId()),eq("METRIC_INPUT_INVALID"));
        verifyNoInteractions(vm,origins);
    }

    /**
     * 批量读写不能替代持久确认，批确认返回的投影无序且未终结点只能继续重试。
     *
     * @throws IOException 配置或校验声明了 I/O 异常的 VM 写入、原点读取替身失败
     */
    @Test void writesAndVerifiesPendingBatchOnceButAcknowledgesOnlyPersistedConfirmation() throws IOException {
        var fixture=new Fixture();
        var first=sample("lisops_host_cpu_utilization_percent_v1",25,NOW);
        var second=sample("lisops_host_memory_total_bytes_v1",1024,NOW);
        var request=request(List.of(first,second));
        var firstPending=receipt(request,first,"PENDING");
        var secondPending=receipt(request,second,"PENDING");
        var firstConfirmed=receipt(request,first,"CONFIRMED");
        var firstPoint=firstPending.point();
        var secondPoint=secondPending.point();
        var outcomes=Map.of(firstPoint.key(),MetricOriginVerifier.Outcome.MATCH,secondPoint.key(),MetricOriginVerifier.Outcome.MATCH);
        var committed=List.of(secondPending,firstConfirmed);
        stubReservations(fixture.receipts,Map.of(first.sampleId(),firstPending,second.sampleId(),secondPending),Map.of());
        when(fixture.origins.verify(anyList())).thenReturn(outcomes);
        when(fixture.receipts.confirmBatch(anyList())).thenReturn(committed);

        var acknowledgement=fixture.service.ingest(request);

        assertThat(acknowledgement.points()).extracting(MetricTypes.PointAck::status)
                .containsExactly(MetricTypes.AckStatus.STORED,MetricTypes.AckStatus.RETRY);
        assertThat(acknowledgement.points()).extracting(MetricTypes.PointAck::sampleId).containsExactly(first.sampleId(),second.sampleId());
        verify(fixture.vm).write(argThat((List<VmMetricsClient.WritePoint> writes)->writes.size()==2
                && writes.getFirst().point().equals(firstPoint) && writes.getLast().point().equals(secondPoint)));
        verify(fixture.origins).verify(List.of(firstPending,secondPending));
        var durable=inOrder(fixture.vm,fixture.origins,fixture.receipts);
        durable.verify(fixture.vm).write(anyList());
        durable.verify(fixture.origins).verify(anyList());
        durable.verify(fixture.receipts).confirmBatch(List.of(firstPending,secondPending));
        verify(fixture.receipts,never()).confirm(any());
    }

    /**
     * 写入和原点读取任一失败都保留全部已预留点，不将批量操作的部分进展误报为成功。
     *
     * @param writeFails true 注入 VM 写入失败，false 注入原点读取失败
     * @throws IOException 配置或校验声明了 I/O 异常的 VM 写入、原点读取替身失败
     */
    @ParameterizedTest @ValueSource(booleans={true,false})
    void vmFailureRetainsEveryReservedPointForRetry(boolean writeFails) throws IOException {
        var fixture=new Fixture();
        var first=sample("lisops_host_cpu_utilization_percent_v1",25,NOW);
        var second=sample("lisops_host_memory_total_bytes_v1",1024,NOW);
        var request=request(List.of(first,second));
        var firstPending=receipt(request,first,"PENDING");
        var secondPending=receipt(request,second,"PENDING");
        stubReservations(fixture.receipts,Map.of(first.sampleId(),firstPending,second.sampleId(),secondPending),Map.of());
        if (writeFails) doThrow(new IOException("fixture unavailable")).when(fixture.vm).write(anyList());
        else when(fixture.origins.verify(anyList())).thenThrow(new IOException("fixture unavailable"));

        var acknowledgement=fixture.service.ingest(request);

        assertThat(acknowledgement.points()).extracting(MetricTypes.PointAck::sampleId).containsExactly(first.sampleId(),second.sampleId());
        assertThat(acknowledgement.points()).extracting(MetricTypes.PointAck::status)
                .containsExactly(MetricTypes.AckStatus.RETRY,MetricTypes.AckStatus.RETRY);
        assertThat(acknowledgement.points()).extracting(MetricTypes.PointAck::reason).containsOnly("VM_UNREADABLE");
        verify(fixture.receipts).schedule(firstPending,"VM_UNREADABLE","UNKNOWN");
        verify(fixture.receipts).schedule(secondPending,"VM_UNREADABLE","UNKNOWN");
        verify(fixture.receipts,never()).confirm(any());
        verify(fixture.receipts,never()).confirmBatch(anyList());
        verify(fixture.receipts,never()).recordAvailable(any());
        if (writeFails) verifyNoInteractions(fixture.origins);
    }

    /**
     * 非法点独立拒绝，合法未决点仍参与同一批原点核验和持久确认。
     *
     * @throws IOException 配置或校验声明了 I/O 异常的 VM 写入、原点读取替身失败
     */
    @Test void invalidSampleDoesNotBlockPendingSampleInTheSameBatch() throws IOException {
        var fixture=new Fixture();
        var invalid=sample("lisops_host_cpu_utilization_percent_v1",101,NOW);
        var valid=sample("lisops_host_memory_total_bytes_v1",1024,NOW);
        var request=request(List.of(invalid,valid));
        var pending=receipt(request,valid,"PENDING");
        var confirmed=receipt(request,valid,"CONFIRMED");
        var point=pending.point();
        var outcomes=Map.of(point.key(),MetricOriginVerifier.Outcome.MATCH);
        var committed=List.of(confirmed);
        stubReservations(fixture.receipts,Map.of(valid.sampleId(),pending),Map.of());
        when(fixture.origins.verify(anyList())).thenReturn(outcomes);
        when(fixture.receipts.confirmBatch(anyList())).thenReturn(committed);

        var acknowledgement=fixture.service.ingest(request);

        assertThat(acknowledgement.points()).extracting(MetricTypes.PointAck::sampleId).containsExactly(invalid.sampleId(),valid.sampleId());
        assertThat(acknowledgement.points()).extracting(MetricTypes.PointAck::status)
                .containsExactly(MetricTypes.AckStatus.REJECTED,MetricTypes.AckStatus.STORED);
        verify(fixture.receipts,times(1)).reserveBatch(argThat(reservations->reservations.size()==1 && reservations.getFirst().sampleId().equals(valid.sampleId())));
        verify(fixture.vm).write(argThat((List<VmMetricsClient.WritePoint> writes)->writes.size()==1 && writes.getFirst().point().equals(point)));
        verify(fixture.receipts).auditInput(request.agentId(),invalid.sampleId(),"METRIC_INPUT_INVALID");
    }

    /**
     * 十分钟重写截止恰界及之后均只能只读核验，十五分钟硬截止仍由数据库 CAS 裁决。
     *
     * @param retryOffsetMillis 重写截止相对固定当前时间的毫秒偏移，覆盖恰界与已过期
     * @throws IOException 配置或校验声明了 I/O 异常的 VM 写入、原点读取替身失败
     */
    @ParameterizedTest @ValueSource(longs={0,-1})
    void expiredReplayWindowCanConfirmFromOriginWithoutRewriting(long retryOffsetMillis) throws IOException {
        var fixture=new Fixture();
        var sample=sample("lisops_host_cpu_utilization_percent_v1",25,NOW);
        var request=request(List.of(sample));
        var pending=receipt(request,sample,"PENDING");
        var confirmed=receipt(request,sample,"CONFIRMED");
        var point=pending.point();
        var retryUntil=NOW.plusMillis(retryOffsetMillis);
        var outcomes=Map.of(point.key(),MetricOriginVerifier.Outcome.MATCH);
        var committed=List.of(confirmed);
        when(pending.retryUntil()).thenReturn(retryUntil);
        stubReservations(fixture.receipts,Map.of(sample.sampleId(),pending),Map.of());
        when(fixture.origins.verify(anyList())).thenReturn(outcomes);
        when(fixture.receipts.confirmBatch(anyList())).thenReturn(committed);

        var acknowledgement=fixture.service.ingest(request);

        assertThat(acknowledgement.points()).extracting(MetricTypes.PointAck::status).containsExactly(MetricTypes.AckStatus.STORED);
        verifyNoInteractions(fixture.vm);
        verify(fixture.origins).verify(List.of(pending));
        verify(fixture.receipts).confirmBatch(List.of(pending));
    }

    /**
     * 同点同值的新关联保持输入顺序，同点异值在预留边界拒绝且绝不混入批量写入。
     *
     * @throws IOException 配置或校验声明了 I/O 异常的 VM 写入、原点读取替身失败
     */
    @Test void duplicatePointAssociationsKeepOrderAndConflictingValueNeverReachesStorage() throws IOException {
        var fixture=new Fixture();
        var first=sample("lisops_host_cpu_utilization_percent_v1",25,NOW);
        var alias=sample("lisops_host_cpu_utilization_percent_v1",25,NOW);
        var conflict=sample("lisops_host_cpu_utilization_percent_v1",26,NOW);
        var last=sample("lisops_host_memory_total_bytes_v1",1024,NOW);
        var request=request(List.of(first,alias,conflict,last));
        var firstPending=receipt(request,first,"PENDING");
        var lastPending=receipt(request,last,"PENDING");
        var firstConfirmed=receipt(request,first,"CONFIRMED");
        var lastConfirmed=receipt(request,last,"CONFIRMED");
        var firstPoint=firstPending.point();
        var lastPoint=lastPending.point();
        var outcomes=Map.of(firstPoint.key(),MetricOriginVerifier.Outcome.MATCH,lastPoint.key(),MetricOriginVerifier.Outcome.MATCH);
        var committed=List.of(lastConfirmed,firstConfirmed);
        var conflictingValue=new ApiException("METRIC_POINT_CONFLICT","fixture conflict",HttpStatus.CONFLICT);
        stubReservations(fixture.receipts,Map.of(first.sampleId(),firstPending,alias.sampleId(),firstPending,last.sampleId(),lastPending),
                Map.of(conflict.sampleId(),conflictingValue));
        when(fixture.origins.verify(anyList())).thenReturn(outcomes);
        when(fixture.receipts.confirmBatch(anyList())).thenReturn(committed);

        var acknowledgement=fixture.service.ingest(request);

        assertThat(acknowledgement.points()).extracting(MetricTypes.PointAck::sampleId)
                .containsExactly(first.sampleId(),alias.sampleId(),conflict.sampleId(),last.sampleId());
        assertThat(acknowledgement.points()).extracting(MetricTypes.PointAck::status)
                .containsExactly(MetricTypes.AckStatus.STORED,MetricTypes.AckStatus.STORED,MetricTypes.AckStatus.REJECTED,MetricTypes.AckStatus.STORED);
        verify(fixture.vm).write(argThat((List<VmMetricsClient.WritePoint> writes)->
                writes.stream().anyMatch(write->write.point().equals(firstPoint))
                && writes.stream().anyMatch(write->write.point().equals(lastPoint))
                && writes.stream().allMatch(write->write.point().equals(firstPoint) && write.measurement()==25
                        || write.point().equals(lastPoint) && write.measurement()==1024)));
        verify(fixture.receipts).auditInput(request.agentId(),conflict.sampleId(),"METRIC_POINT_CONFLICT");
    }

    /**
     * 二十点确认组发生 DAO 或提交异常时只让该组重试，下一组仍能提交且回执顺序不变。
     *
     * @param unavailable 注入首个确认组的 DAO 或事务提交异常
     * @throws IOException 配置或校验声明了 I/O 异常的 VM 写入、原点读取替身失败
     */
    @ParameterizedTest @MethodSource("chunkTransactionFailures")
    void failedConfirmationChunkDoesNotPreventNextChunkFromConfirming(RuntimeException unavailable) throws IOException {
        var fixture=new Fixture();
        var samples=IntStream.range(0,21).mapToObj(index->sample("lisops_host_cpu_utilization_percent_v1",25,NOW.plusMillis(index))).toList();
        var request=request(samples);
        var pending=samples.stream().map(sample->receipt(request,sample,"PENDING")).toList();
        var lastConfirmed=receipt(request,samples.getLast(),"CONFIRMED");
        var committed=List.of(lastConfirmed);
        Map<String,MetricOriginVerifier.Outcome> outcomes=new HashMap<>();
        pending.forEach(receipt->outcomes.put(receipt.point().key(),MetricOriginVerifier.Outcome.MATCH));
        Map<UUID,MetricReceiptRepository.Receipt> reservations=new HashMap<>();
        for (int index=0;index<samples.size();index++) reservations.put(samples.get(index).sampleId(),pending.get(index));
        stubReservations(fixture.receipts,reservations,Map.of());
        when(fixture.origins.verify(anyList())).thenReturn(outcomes);
        when(fixture.receipts.confirmBatch(anyList())).thenThrow(unavailable)
                .thenReturn(committed);

        var acknowledgement=fixture.service.ingest(request);

        assertThat(acknowledgement.points()).extracting(MetricTypes.PointAck::sampleId)
                .containsExactlyElementsOf(samples.stream().map(MetricTypes.Sample::sampleId).toList());
        assertThat(acknowledgement.points().subList(0,20)).extracting(MetricTypes.PointAck::status).containsOnly(MetricTypes.AckStatus.RETRY);
        assertThat(acknowledgement.points().subList(0,20)).extracting(MetricTypes.PointAck::reason).containsOnly("METRIC_METADATA_UNAVAILABLE");
        assertThat(acknowledgement.points().getLast().status()).isEqualTo(MetricTypes.AckStatus.STORED);
        verify(fixture.receipts).confirmBatch(pending.subList(0,20));
        verify(fixture.receipts).confirmBatch(List.of(pending.getLast()));
        verify(fixture.receipts,never()).confirm(any());
    }

    /**
     * 首个预留组发生 DAO 或提交异常时不阻断下一组，未预留点不能进入 VM 写入或成功确认。
     *
     * @param unavailable 注入首个预留组的 DAO 或事务提交异常
     * @throws IOException 配置或校验声明了 I/O 异常的 VM 写入、原点读取替身失败
     */
    @ParameterizedTest @MethodSource("chunkTransactionFailures")
    void failedReservationChunkDoesNotPreventNextChunkFromConfirming(RuntimeException unavailable) throws IOException {
        var fixture=new Fixture();
        var samples=IntStream.range(0,21).mapToObj(index->sample("lisops_host_cpu_utilization_percent_v1",25,NOW.plusMillis(index))).toList();
        var request=request(samples);
        var last=samples.getLast();
        var pending=receipt(request,last,"PENDING");
        var confirmed=receipt(request,last,"CONFIRMED");
        var point=pending.point();
        var outcomes=Map.of(point.key(),MetricOriginVerifier.Outcome.MATCH);
        var committed=List.of(confirmed);
        var current=Map.of(last.sampleId(),pending);
        when(fixture.receipts.reserveBatch(anyList())).thenAnswer(invocation->{
            List<MetricReceiptRepository.Reserve> batch=invocation.getArgument(0);
            assertThat(batch).hasSizeBetween(1,20);
            if (batch.getFirst().sampleId().equals(samples.getFirst().sampleId())) throw unavailable;
            return reservationResults(batch,current,Map.of());
        });
        when(fixture.origins.verify(anyList())).thenReturn(outcomes);
        when(fixture.receipts.confirmBatch(anyList())).thenReturn(committed);

        var acknowledgement=fixture.service.ingest(request);

        assertThat(acknowledgement.points()).extracting(MetricTypes.PointAck::sampleId)
                .containsExactlyElementsOf(samples.stream().map(MetricTypes.Sample::sampleId).toList());
        assertThat(acknowledgement.points().subList(0,20)).extracting(MetricTypes.PointAck::status).containsOnly(MetricTypes.AckStatus.RETRY);
        assertThat(acknowledgement.points().subList(0,20)).extracting(MetricTypes.PointAck::reason).containsOnly("METRIC_METADATA_UNAVAILABLE");
        assertThat(acknowledgement.points().getLast().status()).isEqualTo(MetricTypes.AckStatus.STORED);
        verify(fixture.receipts).reserveBatch(argThat(batch->batch.size()==20 && batch.getFirst().sampleId().equals(samples.getFirst().sampleId())));
        verify(fixture.receipts).reserveBatch(argThat(batch->batch.size()==1 && batch.getFirst().sampleId().equals(last.sampleId())));
        verify(fixture.vm).write(argThat((List<VmMetricsClient.WritePoint> writes)->writes.size()==1 && writes.getFirst().point().equals(point)));
        verify(fixture.origins).verify(List.of(pending));
        verify(fixture.receipts).confirmBatch(List.of(pending));
    }

    /**
     * 分别覆盖语句执行失败和事务提交失败，避免只捕获 DAO 异常而丢失整组重试责任。
     *
     * @return 分别代表行锁获取失败与事务提交失败的参数化异常流
     */
    private static Stream<RuntimeException> chunkTransactionFailures() {
        return Stream.of(new CannotAcquireLockException("fixture transaction lock unavailable"),
                new TransactionSystemException("fixture transaction commit unavailable"));
    }

    /**
     * 一个预留点的数据库失败只让自身重试，左右合法点仍一起写入并持久确认。
     *
     * @throws IOException 配置或校验声明了 I/O 异常的 VM 写入、原点读取替身失败
     */
    @Test void reservationPointFailureDoesNotAbortSuccessfulPeers() throws IOException {
        var fixture=new Fixture();
        var first=sample("lisops_host_cpu_utilization_percent_v1",25,NOW);
        var failed=sample("lisops_host_cpu_utilization_percent_v1",26,NOW.plusMillis(1));
        var last=sample("lisops_host_cpu_utilization_percent_v1",27,NOW.plusMillis(2));
        var request=request(List.of(first,failed,last));
        var firstPending=receipt(request,first,"PENDING");
        var lastPending=receipt(request,last,"PENDING");
        var firstConfirmed=receipt(request,first,"CONFIRMED");
        var lastConfirmed=receipt(request,last,"CONFIRMED");
        var firstPoint=firstPending.point();
        var lastPoint=lastPending.point();
        var outcomes=Map.of(firstPoint.key(),MetricOriginVerifier.Outcome.MATCH,lastPoint.key(),MetricOriginVerifier.Outcome.MATCH);
        var committed=List.of(lastConfirmed,firstConfirmed);
        var unavailable=new CannotAcquireLockException("fixture reservation point unavailable");
        stubReservations(fixture.receipts,Map.of(first.sampleId(),firstPending,last.sampleId(),lastPending),Map.of(failed.sampleId(),unavailable));
        when(fixture.origins.verify(anyList())).thenReturn(outcomes);
        when(fixture.receipts.confirmBatch(anyList())).thenReturn(committed);

        var acknowledgement=fixture.service.ingest(request);

        assertThat(acknowledgement.points()).extracting(MetricTypes.PointAck::sampleId).containsExactly(first.sampleId(),failed.sampleId(),last.sampleId());
        assertThat(acknowledgement.points()).extracting(MetricTypes.PointAck::status)
                .containsExactly(MetricTypes.AckStatus.STORED,MetricTypes.AckStatus.RETRY,MetricTypes.AckStatus.STORED);
        assertThat(acknowledgement.points().get(1).reason()).isEqualTo("METRIC_METADATA_UNAVAILABLE");
        verify(fixture.receipts).reserveBatch(argThat(batch->batch.size()==3));
        verify(fixture.vm).write(argThat((List<VmMetricsClient.WritePoint> writes)->writes.size()==2
                && writes.getFirst().point().equals(firstPoint) && writes.getLast().point().equals(lastPoint)));
        verify(fixture.origins).verify(List.of(firstPending,lastPending));
    }

    /**
     * 批量预留夹具按稳定 sampleId 分配独立结果，避免单点失败被伪装成整组成功。
     *
     * @param repository 需要安装批量预留行为的回执仓储替身
     * @param current 按 sampleId 索引的各点当前持久回执
     * @param failures 按 sampleId 索引的独立预留异常
     */
    private static void stubReservations(MetricReceiptRepository repository,Map<UUID,MetricReceiptRepository.Receipt> current,
                                         Map<UUID,RuntimeException> failures) {
        when(repository.reserveBatch(anyList())).thenAnswer(invocation->{
            List<MetricReceiptRepository.Reserve> batch=invocation.getArgument(0);
            return reservationResults(batch,current,failures);
        });
    }

    /**
     * 每次调用均断言一至二十点预算；返回顺序遵守仓库合同，异常仅绑定到指定采样。
     *
     * @param batch 本次一至二十点的有界预留请求
     * @param current 按 sampleId 索引的成功回执投影
     * @param failures 按 sampleId 索引的预留异常
     * @return 与输入顺序一致且逐点区分回执和异常的预留结果
     */
    private static List<MetricReceiptRepository.ReservationResult> reservationResults(List<MetricReceiptRepository.Reserve> batch,
            Map<UUID,MetricReceiptRepository.Receipt> current,Map<UUID,RuntimeException> failures) {
        assertThat(batch).hasSizeBetween(1,20);
        return batch.stream().map(reservation->new MetricReceiptRepository.ReservationResult(reservation,
                current.get(reservation.sampleId()),failures.get(reservation.sampleId()))).toList();
    }

    /**
     * 创建固定身份、可变观测的内部请求，禁止测试通过探针载荷自报主机标签。
     *
     * @param samples 保持原有顺序的结构合法观测
     * @return 使用固定权威主机与探针身份的内部接收请求
     */
    private static MetricTypes.Ingest request(List<MetricTypes.Sample> samples) {
        return new MetricTypes.Ingest(new EntityId(11L),
                new EntityId(22L),1,"fixture","fixture",1,"a".repeat(43),samples);
    }

    /**
     * 创建无值接收投影，测试只控制真实编排需要的身份、期限和持久状态。
     *
     * @param request 提供主机与探针权威身份的接收请求
     * @param sample 提供系列标签和整数毫秒的原始采样
     * @param status 该场景需要模拟的持久回执状态
     * @return 带规范点身份、固定期限和指定状态的无值回执替身
     */
    private static MetricReceiptRepository.Receipt receipt(MetricTypes.Ingest request,MetricTypes.Sample sample,String status) {
        var receipt=mock(MetricReceiptRepository.Receipt.class);
        var series=MetricPointIdentity.series(request.hostId(),request.agentId(),new MetricTypes.Series(sample.metric(),sample.dimensions()));
        var point=MetricPointIdentity.point(series,sample.collectedAt());
        var retryUntil=NOW.plusSeconds(600);
        var hardDeadline=NOW.plusSeconds(900);
        when(receipt.point()).thenReturn(point);
        when(receipt.status()).thenReturn(status);
        when(receipt.reason()).thenReturn(status);
        when(receipt.retryUntil()).thenReturn(retryUntil);
        when(receipt.hardDeadline()).thenReturn(hardDeadline);
        return receipt;
    }

    /** 每个测试使用独立依赖和固定数据库时间，不以模拟成功代替真实 VM／PG 集成。 */
    private static final class Fixture {
        private final MetricIdentityGuard identities=mock(MetricIdentityGuard.class);
        private final MetricReceiptRepository receipts=mock(MetricReceiptRepository.class);
        private final VmMetricsClient vm=mock(VmMetricsClient.class);
        private final MetricOriginVerifier origins=mock(MetricOriginVerifier.class);
        private final MetricIngestionService service=new MetricIngestionServiceImpl(identities,receipts,vm,origins);

        /** 固定权威接收时间，让重写截止的恰界判断可重放。 */
        private Fixture() { when(receipts.databaseNow()).thenReturn(NOW); }
    }

    /**
     * 构造固定目录或明确未知目录的结构合法观测。
     * @param metric 目录名
     * @param measurement 业务数值
     * @param now 固定测试时钟
     * @return 类型完整的外部采样
     */
    private static MetricTypes.Sample sample(String metric,double measurement,Instant now) {
        return new MetricTypes.Sample(UUID.randomUUID(),metric,Map.of(),now.toEpochMilli()-1000,measurement,1000,MetricTypes.Availability.AVAILABLE,null);
    }
}
