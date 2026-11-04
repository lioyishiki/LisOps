package io.lisops.controlplane.schedule.validation;

import io.lisops.controlplane.schedule.dto.ScheduleDtos;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.zone.ZoneRules;
import java.time.zone.ZoneRulesException;
import java.time.zone.ZoneRulesProvider;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.stereotype.Component;

/** 统一预览与触发的时区裁决：春季空洞跳过，秋季重复本地时刻只取较早UTC。 */
@Component
public class ZonedOccurrenceResolver {
    private final QuartzSixFieldValidator validator;

    /** 注入唯一Cron解析边界。 @param validator 严格Quartz子集校验器 */
    public ZonedOccurrenceResolver(QuartzSixFieldValidator validator) { this.validator=validator; }

    /**
     * 返回当前JVM实际IANA版本，拒绝固定偏移替代IANA区域。
     * @param zoneId IANA区域标识
     * @return 本JVM安装的最新tzdb版本
     */
    public String tzdbVersion(String zoneId) {
        try {
            if (!ZoneId.getAvailableZoneIds().contains(zoneId)) throw QuartzSixFieldValidator.invalid("必须使用已安装的IANA时区");
            return ZoneRulesProvider.getVersions(zoneId).lastKey();
        } catch (ZoneRulesException invalid) {
            throw QuartzSixFieldValidator.invalid("IANA时区不存在");
        }
    }

    /**
     * 不创建任务地预览下五次；显式版本必须与运行时一致。
     * @param request 预览输入
     * @param now 默认预览起点
     * @return UTC与带偏移本地时间
     */
    public ScheduleDtos.Preview preview(ScheduleDtos.PreviewRequest request,Instant now) {
        String actual=tzdbVersion(request.zoneId());
        if (request.tzdbVersion()!=null && !request.tzdbVersion().isBlank() && !actual.equals(request.tzdbVersion()))
            throw QuartzSixFieldValidator.invalid("tzdb版本已变化，请重新预览并修改计划后审批");
        Instant after=request.after()==null?now:request.after();
        return new ScheduleDtos.Preview(request.cron(),request.zoneId(),actual,
                occurrences(request.cron(),request.zoneId(),after,5));
    }

    /**
     * 按本地候选和真实ZoneRules计算下一次，不让运行机器默认时区参与裁决。
     * @param configuration 已保存的版本化计划
     * @param after 严格排除的UTC起点
     * @return 下一次触发的UTC
     */
    public Instant next(ScheduleDtos.Configuration configuration,Instant after) {
        requireVersion(configuration);
        return occurrences(configuration.cron(),configuration.zoneId(),after,1).getFirst().scheduledAtUtc();
    }

    /** 配置落库和运行共用实际版本核验。 @param configuration 已保存的固定配置 */
    public void requireVersion(ScheduleDtos.Configuration configuration) {
        if (!tzdbVersion(configuration.zoneId()).equals(configuration.tzdbVersion()))
            throw QuartzSixFieldValidator.invalid("计划tzdb版本与运行节点不一致，必须改版重新审批");
    }

    /** 有界汇总遗漏，不为停机期间每一个时刻补建数据库记录。 */
    public record DueSummary(Instant firstDue,Instant latestDue,Instant nextFireAt,long count) {}

    /**
     * 每分钟计划停机三十天仍只保存一个汇总；超出计算预算明确拒绝而不错误推进水位。
     * @param configuration 当前固定配置
     * @param firstDue 原水位
     * @param now 实际裁决时刻
     * @return 原始触发计数、最新一次和下次水位
     */
    public DueSummary due(ScheduleDtos.Configuration configuration,Instant firstDue,Instant now) {
        requireVersion(configuration);
        CronExpression expression=validator.parse(configuration.cron());
        ZoneId zone=ZoneId.of(configuration.zoneId());
        Instant cursor=firstDue; Instant latest=firstDue; long count=0;
        while (!cursor.isAfter(now) && count<100000) {
            latest=cursor; count++;
            cursor=nextOccurrence(expression,zone,cursor).scheduledAtUtc();
        }
        if (!cursor.isAfter(now)) throw QuartzSixFieldValidator.invalid("计划遗漏超过十万次计算预算，需停用并改版重新审批");
        return new DueSummary(firstDue,latest,cursor,count);
    }

    /** 五次预览和单次触发共享同一候选枚举；候选有上限，损坏配置不会无限循环。 */
    private List<ScheduleDtos.Occurrence> occurrences(String source,String zoneId,Instant after,int count) {
        CronExpression expression=validator.parse(source);
        ZoneId zone=ZoneId.of(zoneId);
        List<ScheduleDtos.Occurrence> occurrences=new ArrayList<>();
        Instant cursor=after;
        for (int index=0;index<count;index++) {
            var occurrence=nextOccurrence(expression,zone,cursor);
            occurrences.add(occurrence); cursor=occurrence.scheduledAtUtc();
        }
        validateUtcIntervals(occurrences);
        return List.copyOf(occurrences);
    }

    /** 跳过不存在或已经走过的DST候选，枚举由Spring引擎拥有。 */
    private ScheduleDtos.Occurrence nextOccurrence(CronExpression expression,ZoneId zone,Instant after) {
        LocalDateTime cursor=LocalDateTime.ofInstant(after,zone);
        for (int checked=0;checked<10000;checked++) {
            cursor=expression.next(cursor);
            if (cursor==null) throw QuartzSixFieldValidator.invalid("Cron没有足够的未来触发时刻");
            var candidate=occurrence(cursor,zone.getRules(),after);
            if (candidate.isPresent()) return candidate.get();
        }
        throw QuartzSixFieldValidator.invalid("Cron候选超过有界解析预算");
    }

    /** DST空洞没有偏移，重叠只取能产生更早UTC的偏移，绝不补发第二次。 */
    private java.util.Optional<ScheduleDtos.Occurrence> occurrence(LocalDateTime local,ZoneRules rules,Instant after) {
        return rules.getValidOffsets(local).stream().min(Comparator.comparing(local::toInstant))
                .filter(offset -> local.toInstant(offset).isAfter(after))
                .map(offset -> new ScheduleDtos.Occurrence(local.toInstant(offset),local.atOffset(offset).toString(),offset.toString()));
    }

    /** 运行时再次核验UTC严格递增和六十秒下界，版本错误不能转成密集触发。 */
    private void validateUtcIntervals(List<ScheduleDtos.Occurrence> occurrences) {
        for (int index=1;index<occurrences.size();index++)
            if (Duration.between(occurrences.get(index-1).scheduledAtUtc(),occurrences.get(index).scheduledAtUtc()).getSeconds()<60)
                throw QuartzSixFieldValidator.invalid("UTC触发间隔不得小于60秒");
    }
}
