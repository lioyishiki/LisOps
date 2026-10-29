package io.lisops.controlplane.evidence.validation;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.lisops.contracts.EntityId;
import io.lisops.controlplane.evidence.dto.EvidenceTypes;
import io.lisops.foundation.http.ApiException;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import static io.lisops.controlplane.support.TestEntityIds.nextId;
import static org.assertj.core.api.Assertions.*;

/** 验证证据只读白名单、关联、截止与缺失状态，不运行真实OS采集。 */
class EvidenceResponsePolicyTest {
    private final ObjectMapper json=new ObjectMapper().registerModule(new io.lisops.foundation.http.EntityIdJsonModule());
    private final Instant now=Instant.parse("2026-10-27T00:00:00Z");
    private final EntityId host=nextId(),agent=nextId();
    private final UUID correlation=UUID.randomUUID();
    /** 合法七字段进程内容可归档，CPU缺失保持null。 */
    @Test void approvesOnlyDeclaredProcessFields() {
        var response=response(processContent());
        assertThatCode(()->EvidenceResponsePolicy.validate(request(),response,now)).doesNotThrowAnyException();
    }
    /** env/命令行等任意额外字段在平台侧再次拒绝。 */
    @Test void rejectsSensitiveExtraProcessFields() {
        var content=processContent(); ((ObjectNode)content.withArray("processes").get(0)).put("cmdline","synthetic-secret");
        assertThatThrownBy(()->EvidenceResponsePolicy.validate(request(),response(content),now)).isInstanceOf(ApiException.class);
    }
    /** 旧代、错关联或恰好到期响应都不能交付。 */
    @Test void rejectsDeadlineAndWrongEpoch() {
        assertThatThrownBy(()->EvidenceResponsePolicy.validate(request(),response(processContent()),now.plusSeconds(10))).isInstanceOf(ApiException.class);
        var original=response(processContent());
        var stale=new EvidenceTypes.Response(host,agent,2,correlation,original.evidenceType(),original.status(),original.reason(),now,now,original.source(),false,Set.of(),original.content());
        assertThatThrownBy(()->EvidenceResponsePolicy.validate(request(),stale,now)).isInstanceOf(ApiException.class);
    }
    /** 来源不可用必须作为不可用返回，不能包装成空而健康。 */
    @Test void unavailableSourceNeverBecomesHealthyEmptyEvidence() {
        var unavailable=new EvidenceTypes.Response(host,agent,3,correlation,EvidenceTypes.Type.PROCESS_SNAPSHOT,EvidenceTypes.Status.UNAVAILABLE,"OS_UNSUPPORTED",now,now,"os-process",false,Set.of("UNAVAILABLE"),json.createObjectNode());
        assertThatThrownBy(()->EvidenceResponsePolicy.validate(request(),unavailable,now)).isInstanceOf(ApiException.class).extracting("code").isEqualTo("EVIDENCE_SOURCE_UNAVAILABLE");
    }
    /** 超量进程和不受控CPU数据都明确拒绝。 */
    @Test void rejectsExcessProcessesAndNonFiniteCpu() {
        var content=processContent(); content.withArray("processes").add(content.withArray("processes").get(0).deepCopy());
        assertThatThrownBy(()->EvidenceResponsePolicy.validate(request(),response(content),now)).isInstanceOf(ApiException.class);
        var finite=processContent(); ((ObjectNode)finite.withArray("processes").get(0)).put("cpuPercent",Double.NaN);
        assertThatThrownBy(()->EvidenceResponsePolicy.validate(request(),response(finite),now)).isInstanceOf(ApiException.class);
    }
    /** 真实间隔可含调度开销，但文本伪装整数与不相符的采样时间拒绝。 */
    @Test void rejectsCoercedMetadataAndInconsistentWindow() {
        var content=processContent(); content.put("sampleWindowMs","500");
        assertThatThrownBy(()->EvidenceResponsePolicy.validate(request(),response(content),now)).isInstanceOf(ApiException.class);
        var inconsistent=processContent(); inconsistent.put("sampleStart",now.minusSeconds(3).toString());
        assertThatThrownBy(()->EvidenceResponsePolicy.validate(request(),response(inconsistent),now)).isInstanceOf(ApiException.class);
    }
    /** 缺失CPU与元数据必须有明确质量，不能把null冒充完整来源。 */
    @Test void rejectsUnexplainedMissingProcessMetadata() {
        var content=processContent(); var original=response(content);
        var healthy=new EvidenceTypes.Response(host,agent,3,correlation,original.evidenceType(),original.status(),"OK",now,now,"os-process",false,Set.of("GOOD"),content);
        assertThatThrownBy(()->EvidenceResponsePolicy.validate(request(),healthy,now)).isInstanceOf(ApiException.class);
    }
    /**
     * 固定一个批准进程采集请求。
     * @return 测试可信请求
     */
    private EvidenceTypes.Request request() {
        var authorization=new EvidenceTypes.Authorization(nextId(),host,"evidence:read","test-generation",1,"evidence-v1");
        return new EvidenceTypes.Request(host,agent,3,correlation,EvidenceTypes.Type.PROCESS_SNAPSHOT,now.plusSeconds(10),authorization,Map.of("limit",1,"sampleWindowMs",500));
    }
    /**
     * 构造七字段合规的合成进程内容。
     * @return 测试内容
     */
    private ObjectNode processContent() {
        var content=json.createObjectNode(); content.put("sampleStart",now.minusMillis(500).toString()).put("sampleEnd",now.toString())
                .put("sampleWindowMs",500).put("cpuNormalization","MACHINE_CAPACITY_PERCENT").put("logicalCores",4);
        content.putArray("processes").addObject().put("pid",123).put("ppid",1).put("name","synthetic-process")
                .putNull("cpuPercent").put("rssBytes",4096).put("status","RUNNING").putNull("startedAt");
        return content;
    }
    /**
     * 绑定当前可信关联和内容。
     * @param content 测试进程内容
     * @return 测试响应
     */
    private EvidenceTypes.Response response(ObjectNode content) { return new EvidenceTypes.Response(host,agent,3,correlation,EvidenceTypes.Type.PROCESS_SNAPSHOT,
            EvidenceTypes.Status.AVAILABLE,"OK",now,now,"os-process",false,Set.of("INSUFFICIENT_SAMPLE","METADATA_UNAVAILABLE"),content); }
}
