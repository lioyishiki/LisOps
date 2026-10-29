package io.lisops.controlplane.evidence.validation;

import com.fasterxml.jackson.databind.JsonNode;
import io.lisops.controlplane.evidence.dto.EvidenceTypes;
import io.lisops.foundation.http.ApiException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.HashSet;
import java.util.Set;
import org.springframework.http.HttpStatus;

/** 独立校验OS证据白名单和真实关联，不信任Gateway之外的自报字段。 */
public final class EvidenceResponsePolicy {
    private static final Set<String> PROCESS_FIELDS=Set.of("pid","ppid","name","cpuPercent","rssBytes","status","startedAt");
    private static final Set<String> PROCESS_STATUSES=Set.of("R","S","D","Z","T","t","W","X","x","K","P","I",
            "RUNNING","UNAVAILABLE","PERMISSION_DENIED","EXITED_DURING_SAMPLE");
    /** 禁止实例化边界策略。 */
    private EvidenceResponsePolicy() {}
    /**
     * 核验当前请求身份、期限、来源和内容白名单。
     * @param request 已签发请求
     * @param response Gateway关联响应
     * @param now 当前平台时刻
     * @throws io.lisops.foundation.http.ApiException 响应身份、连接代际、关联、期限、来源、状态、质量或批准内容不合法，或来源不可用
     */
    public static void validate(EvidenceTypes.Request request,EvidenceTypes.Response response,Instant now) {
        if (response==null || !request.hostId().equals(response.hostId()) || !request.agentId().equals(response.agentId())
                || request.connectionEpoch()!=response.connectionEpoch() || !request.correlationId().equals(response.correlationId())
                || request.evidenceType()!=response.evidenceType() || !now.isBefore(request.deadline())
                || response.collectedAt()==null || response.receivedAt()==null || response.source()==null
                || !response.source().matches("[A-Za-z0-9_-]{1,128}") || response.quality()==null || response.content()==null
                || !response.content().isObject()) throw rejected();
        for (String reason:response.quality()) if (reason==null || !reason.matches("[A-Z][A-Z0-9_]{0,63}")) throw rejected();
        if (response.status()!=EvidenceTypes.Status.AVAILABLE) throw EvidenceResponsePolicy.unavailable("EVIDENCE_SOURCE_UNAVAILABLE");
        if (!"OK".equals(response.reason()) || response.collectedAt().isAfter(response.receivedAt().plusSeconds(120))
                || response.receivedAt().isAfter(now) || !response.receivedAt().isBefore(request.deadline())
                || response.receivedAt().isBefore(request.deadline().minusSeconds(10))) throw rejected();
        if (request.evidenceType()==EvidenceTypes.Type.PROCESS_SNAPSHOT) processes(request,response);
        else logs(request,response.content());
    }
    /**
     * 拒绝额外进程字段，CPU缺失保持null，不把秘密进程参数带入归档。
     * @param request 原请求
     * @param response 进程内容及缺失质量
     * @throws io.lisops.foundation.http.ApiException 进程顶层字段、数量、逻辑核数、CPU 归一化、进程内容或唯一 PID 不符合批准合同
     */
    private static void processes(EvidenceTypes.Request request,EvidenceTypes.Response response) {
        JsonNode content=response.content();
        fields(content,Set.of("processes","sampleStart","sampleEnd","sampleWindowMs","cpuNormalization","logicalCores"));
        var processes=content.path("processes");
        if (!processes.isArray() || processes.size()>(Integer)request.parameters().get("limit")
                || !"MACHINE_CAPACITY_PERCENT".equals(content.path("cpuNormalization").asText())
                || !integer(content.path("logicalCores"),1,1048576)) throw rejected();
        processWindow(request,response); Set<Long> pids=new HashSet<>();
        for (var process:processes) {
            process(process,response.quality(),response.collectedAt());
            if (!pids.add(process.path("pid").asLong())) throw rejected();
        }
    }
    /**
     * 采样请求限制等待时间，实际批次间隔另行核对，不能把调度开销误当成违约。
     * @param request 请求窗口
     * @param response 真实双采样元数据
     * @throws io.lisops.foundation.http.ApiException 采样时间格式、真实间隔、起止顺序或采样结束时间不符合原请求
     */
    private static void processWindow(EvidenceTypes.Request request,EvidenceTypes.Response response) {
        var content=response.content();
        Instant start=instant(content.path("sampleStart")),end=instant(content.path("sampleEnd"));
        long elapsed=Duration.between(start,end).toMillis();
        if (!start.isBefore(end) || !end.equals(response.collectedAt())
                || !integer(content.path("sampleWindowMs"),(Integer)request.parameters().get("sampleWindowMs"),9999)
                || Math.abs(elapsed-content.path("sampleWindowMs").asLong())>50
                || start.isBefore(request.deadline().minusSeconds(130))) throw rejected();
    }
    /**
     * 仅放行七个批准字段，缺失必须保留明确质量，不能伪造零值。
     * @param process 单进程对象
     * @param quality 批次质量原因
     * @param collectedAt 采样结束
     * @throws io.lisops.foundation.http.ApiException 进程字段、标识、短名、状态、CPU、内存、启动时间或缺失质量不符合合同
     */
    private static void process(JsonNode process,Set<String> quality,Instant collectedAt) {
        fields(process,PROCESS_FIELDS);
        if (!integer(process.path("pid"),1,4294967295L) || !integer(process.path("ppid"),0,4294967295L)
                || !safeName(process.path("name")) || !process.path("status").isTextual()
                || !PROCESS_STATUSES.contains(process.path("status").asText())) throw rejected();
        var cpu=process.get("cpuPercent"); var rss=process.get("rssBytes"); var started=process.get("startedAt");
        if (cpu.isNull()) { if (!quality.contains("INSUFFICIENT_SAMPLE")) throw rejected(); }
        else if (!cpu.isNumber() || !Double.isFinite(cpu.asDouble()) || cpu.asDouble()<0 || cpu.asDouble()>100) throw rejected();
        if (rss.isNull() || started.isNull()) { if (!quality.contains("METADATA_UNAVAILABLE")) throw rejected(); }
        if (!rss.isNull() && !integer(rss,0,Long.MAX_VALUE)) throw rejected();
        if (!started.isNull() && instant(started).isAfter(collectedAt)) throw rejected();
        if ("PERMISSION_DENIED".equals(process.path("status").asText()) && !quality.contains("PERMISSION_DENIED")) throw rejected();
    }
    /**
     * 名称只接受受限短名称，不接收路径、控制字符或超出UTF-8字节预算的文本。
     * @param name 进程短名
     * @return 是否符合白名单
     */
    private static boolean safeName(JsonNode name) {
        if (!name.isTextual() || name.asText().getBytes(StandardCharsets.UTF_8).length>128) return false;
        return name.asText().codePoints().noneMatch(character->character<32 || character==127 || character=='/' || character=='\\');
    }
    /**
     * JSON整数不能经文本或浮点强转进入可信字段。
     * @param number 外部数值
     * @param minimum 最小值
     * @param maximum 最大值
     * @return 是否在闭区间内
     */
    private static boolean integer(JsonNode number,long minimum,long maximum) {
        return number.isIntegralNumber() && number.canConvertToLong() && number.asLong()>=minimum && number.asLong()<=maximum;
    }
    /**
     * 校验单源窗口、行数和UTF-8字节上限；每行只含时间与脱敏文本。
     * @param request 原请求
     * @param content 日志内容
     * @throws io.lisops.foundation.http.ApiException 日志来源、窗口、行数、行字段、时间或 UTF-8 字节预算不符合原请求
     */
    private static void logs(EvidenceTypes.Request request,JsonNode content) {
        fields(content,Set.of("lines","sourceId","windowStart","windowEnd","unparseableLines"));
        var lines=content.path("lines");
        if (!lines.isArray() || lines.size()>(Integer)request.parameters().get("limit")
                || !request.parameters().get("sourceId").equals(content.path("sourceId").asText())
                || !request.parameters().get("start").equals(instant(content.path("windowStart")))
                || !request.parameters().get("end").equals(instant(content.path("windowEnd")))
                || !integer(content.path("unparseableLines"),0,Long.MAX_VALUE)) throw rejected();
        int bytes=0;
        for (var line:lines) {
            fields(line,Set.of("timestamp","text"));
            if (!line.path("text").isTextual() || !line.path("timestamp").isTextual()) throw rejected();
            Instant timestamp=instant(line.path("timestamp"));
            if (timestamp.isBefore((Instant)request.parameters().get("start")) || !timestamp.isBefore((Instant)request.parameters().get("end"))) throw rejected();
            bytes+=line.path("text").asText().getBytes(StandardCharsets.UTF_8).length;
        }
        if (bytes>65536) throw rejected();
    }
    /**
     * 拒绝未知字段，不以忽略字段的方式隐藏采集越权。
     * @param object 外部JSON对象
     * @param allowed 该类型唯一批准字段
     * @throws io.lisops.foundation.http.ApiException 外部内容不是对象，或字段集合与该类型白名单不完全相同
     */
    private static void fields(JsonNode object,Set<String> allowed) {
        if (!object.isObject()) throw rejected();
        Set<String> names=new HashSet<>(); object.fieldNames().forEachRemaining(names::add);
        if (!allowed.equals(names)) throw rejected();
    }
    /**
     * 解析可信类型化时间，非法字符串作为来源格式错误拒绝。
     * @param encoded 外部时间字段
     * @return UTC时刻
     * @throws io.lisops.foundation.http.ApiException 外部时间不是文本，或无法解析为合法的 UTC 时刻
     */
    private static Instant instant(JsonNode encoded) {
        if (!encoded.isTextual()) throw rejected();
        try { return Instant.parse(encoded.asText()); }
        catch (DateTimeParseException invalid) { throw rejected(); }
    }
    /**
     * 构造响应关联或批准内容校验失败的固定错误。
     * @return 固定证据关联/内容错误
     */
    private static io.lisops.foundation.http.ApiException rejected() {
        return new io.lisops.foundation.http.ApiException("EVIDENCE_RESPONSE_REJECTED","证据关联或内容不符合批准合同",org.springframework.http.HttpStatus.BAD_GATEWAY);
    }

    /**
     * 构造明确来源不可用异常。
     * @param reason 固定原因
     * @return 不可用异常
     */
    public static ApiException unavailable(String reason) { return new ApiException(reason,"证据来源当前不可用",HttpStatus.SERVICE_UNAVAILABLE); }
}
