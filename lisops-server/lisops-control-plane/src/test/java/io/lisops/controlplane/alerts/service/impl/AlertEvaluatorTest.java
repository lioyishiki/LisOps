package io.lisops.controlplane.alerts.service.impl;

import io.lisops.controlplane.alerts.dto.AlertTypes;
import io.lisops.controlplane.alerts.repository.AlertRuleRepository;
import io.lisops.controlplane.metrics.service.MetricQueryService;
import io.lisops.foundation.http.ApiException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import static io.lisops.controlplane.support.TestEntityIds.nextId;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** 将VM来源不可用与真实空点结果分离，查询失败不能推进无数据告警。 */
class AlertEvaluatorTest {
    private final AlertRuleRepository rules=mock(AlertRuleRepository.class);
    private final MetricQueryService metrics=mock(MetricQueryService.class);
    private final AlertEvaluationTransaction transaction=mock(AlertEvaluationTransaction.class);
    private final Instant now=Instant.parse("2026-10-27T00:00:00Z");
    private final AlertEvaluator evaluator=new AlertEvaluator(rules,metrics,transaction,Clock.fixed(now,ZoneOffset.UTC));

    /** VM故障保留原窗口和生命周期，不把来源失败转换成采集停采。 */
    @Test void vmFailureDoesNotAdvanceNoDataState() {
        when(metrics.confirmed(any())).thenThrow(new ApiException("VM_UNAVAILABLE","来源不可用",HttpStatus.SERVICE_UNAVAILABLE));
        assertThatThrownBy(()->evaluator.evaluate(rule())).isInstanceOf(ApiException.class); verifyNoInteractions(transaction);
    }

    /** 只有成功的真实空查询才进入无数据时间判断事务。 */
    @Test void successfulEmptyReadCanEvaluateNoData() {
        var rule=rule(); when(metrics.confirmed(any())).thenReturn(List.of()); evaluator.evaluate(rule);
        verify(transaction).apply(rule,List.of(),now);
    }

    /**
     * 构造合成启用规则，不访问数据库或VM。
     * @return 合成配置
     */
    private AlertTypes.Rule rule() {
        return new AlertTypes.Rule(nextId(),new AlertTypes.RuleRequest(nextId(),nextId(),"synthetic-rule",
                "lisops_host_cpu_utilization_percent_v1",Map.of(),AlertTypes.Operator.GT,80,AlertTypes.Operator.LT,60,AlertTypes.Severity.WARNING,true,0),now,now);
    }
}
