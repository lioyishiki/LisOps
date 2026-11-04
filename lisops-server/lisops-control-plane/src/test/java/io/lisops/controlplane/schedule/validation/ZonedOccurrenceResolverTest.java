package io.lisops.controlplane.schedule.validation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.lisops.contracts.EntityId;
import io.lisops.controlplane.schedule.dto.ScheduleDtos;
import io.lisops.foundation.http.ApiException;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** 固定真实tzdb边界，防预览与调度各自解释Cron或重复秋季本地时刻。 */
class ZonedOccurrenceResolverTest {
    private final ZonedOccurrenceResolver resolver=new ZonedOccurrenceResolver(new QuartzSixFieldValidator());

    /** Quartz数字星期一代表星期日，不能误用Spring的一代表星期一。 */
    @Test void quartzNumericWeekdaysKeepTheirMeaning() {
        var preview=resolver.preview(new ScheduleDtos.PreviewRequest("0 0 1 ? * 1","Asia/Shanghai",null,null),Instant.parse("2026-11-02T00:00:00Z"));
        assertThat(preview.occurrences().getFirst().scheduledAtUtc()).isEqualTo(Instant.parse("2026-11-07T17:00:00Z"));
        assertThat(preview.occurrences()).hasSize(5);
    }
    /** 六字段、日周互斥和六十秒下界均在任何数据库写入前拒绝。 */
    @ParameterizedTest @ValueSource(strings={"*/30 * * * * ?","0,30 * * * * ?","0 0 1 1 * MON","0 0 1 ? * ?",
            "0 0 1 * * *","0 0 1 * * ? 2026","0 0 1 L * ?","0 0 1 1W * ?","0 0 1 ? * MON#2","0 0 1 ? * 0","0 0 1 ? * 999999999999999999999999999"})
    void rejectsUnsupportedOrDenseCron(String cron) {
        assertThatThrownBy(() -> resolver.preview(new ScheduleDtos.PreviewRequest(cron,"Asia/Shanghai",null,null),Instant.parse("2026-01-01T00:00:00Z")))
                .isInstanceOf(ApiException.class);
    }
    /** 春季不存在的02:30必须完全跳过，不平移成03:30。 */
    @Test void springGapSkipsMissingLocalTime() {
        var preview=resolver.preview(new ScheduleDtos.PreviewRequest("0 30 2 * * ?","America/New_York",null,null),Instant.parse("2026-03-08T00:00:00Z"));
        assertThat(preview.occurrences().getFirst().scheduledAtUtc()).isEqualTo(Instant.parse("2026-03-09T06:30:00Z"));
        assertThat(preview.occurrences().getFirst().offset()).isEqualTo("-04:00");
    }
    /** 秋季重复01:30只保留05:30Z；即使从第二个小时内部恢复也不能补06:30Z。 */
    @Test void fallOverlapKeepsOnlyEarlierUtc() {
        var request=new ScheduleDtos.PreviewRequest("0 30 1 * * ?","America/New_York",null,null);
        var preview=resolver.preview(request,Instant.parse("2026-11-01T00:00:00Z"));
        assertThat(preview.occurrences().getFirst().scheduledAtUtc()).isEqualTo(Instant.parse("2026-11-01T05:30:00Z"));
        var restored=resolver.preview(request,Instant.parse("2026-11-01T06:00:00Z"));
        assertThat(restored.occurrences().getFirst().scheduledAtUtc()).isEqualTo(Instant.parse("2026-11-02T06:30:00Z"));
        var configuration=configuration("0 30 1 * * ?","America/New_York");
        assertThat(resolver.next(configuration,Instant.parse("2026-11-01T00:00:00Z")))
                .isEqualTo(preview.occurrences().getFirst().scheduledAtUtc());
    }
    /** 缺失区域或实际版本变化必须拒绝，不回退机器时区。 */
    @Test void rejectsUnknownZoneAndStaleTzdb() {
        assertThatThrownBy(() -> resolver.tzdbVersion("Mars/Olympus")).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> resolver.preview(new ScheduleDtos.PreviewRequest("0 * * * * ?","Asia/Shanghai","1900a",null),Instant.EPOCH))
                .isInstanceOf(ApiException.class);
    }
    /** 停机三十天按原始水位汇总，不为每个遗漏创建数据库任务。 */
    @Test void summarizesThirtyDaysWithoutAReplayStorm() {
        var due=resolver.due(configuration("0 * * * * ?","Asia/Shanghai"),Instant.parse("2026-10-01T00:00:00Z"),Instant.parse("2026-10-31T00:00:00Z"));
        assertThat(due.count()).isEqualTo(43201);
        assertThat(due.latestDue()).isEqualTo(Instant.parse("2026-10-31T00:00:00Z"));
        assertThat(due.nextFireAt()).isEqualTo(Instant.parse("2026-10-31T00:01:00Z"));
    }
    /** 固定配置保留真实JVM版本，让预览与推进共享同一解释。 */
    private ScheduleDtos.Configuration configuration(String cron,String zone) {
        return new ScheduleDtos.Configuration("只读巡检",Set.of(new EntityId(1)),"id",Map.of(),30,cron,zone,
                resolver.tzdbVersion(zone),ScheduleDtos.MisfirePolicy.FIRE_ONCE_NOW,ScheduleDtos.OverlapPolicy.SKIP,ScheduleDtos.ApprovalPolicy.FIXED_PLAN_WINDOW);
    }
}
