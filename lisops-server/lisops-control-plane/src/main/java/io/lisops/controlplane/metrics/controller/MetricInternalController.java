package io.lisops.controlplane.metrics.controller;

import io.lisops.controlplane.metrics.service.MetricDiscardService;
import io.lisops.controlplane.metrics.service.MetricIngestionService;
import io.lisops.controlplane.metrics.validation.MetricJson;
import io.lisops.foundation.metrics.MetricTypes;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** 承接受机器令牌保护的指标批次和无值摘要，不对公众开放 VM 接口。 */
@RestController
public class MetricInternalController {
    private final MetricJson json;
    private final MetricIngestionService ingestion;
    private final MetricDiscardService discards;

    /**
     * 注入严格协议与独立接收业务。
     * @param json 严格有界解码
     * @param ingestion 逐点指标接收
     * @param discards 无值摘要接收
     */
    public MetricInternalController(MetricJson json,MetricIngestionService ingestion,MetricDiscardService discards) {
        this.json=json; this.ingestion=ingestion; this.discards=discards;
    }

    /**
     * 返回逐点结果，只有 PG 期限 CAS 确认提交才可能 STORED。
     * @param body 机器边界提供的有界请求字节
     * @return 部分成功回执
     */
    @PostMapping("/internal/agent/v1/metrics/batches")
    public MetricTypes.Ack ingest(@RequestBody byte[] body) { return ingestion.ingest(json.read(body,MetricTypes.Ingest.class)); }

    /**
     * 摘要接收成功不意味着任何指标点成功或可以被删除。
     * @param body 可信连接上下文和无值摘要字节
     * @return 仅摘要持久接收回执
     */
    @PostMapping("/internal/agent/v1/metrics/discards")
    public MetricTypes.DiscardAck discard(@RequestBody byte[] body) { return discards.receive(json.read(body,MetricTypes.DiscardIngest.class)); }
}
