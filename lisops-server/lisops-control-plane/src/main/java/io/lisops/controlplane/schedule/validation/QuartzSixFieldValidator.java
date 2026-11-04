package io.lisops.controlplane.schedule.validation;

import io.lisops.foundation.http.ApiException;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.stereotype.Component;

/** 复用Spring成熟Cron引擎，并明确适配Quartz数字星期，避免两者语义悄然不同。 */
@Component
public class QuartzSixFieldValidator {
    private static final Pattern DIGITS=Pattern.compile("\\d+");
    private static final Pattern FIELD=Pattern.compile("[0-9A-Z*?,/\\-]+");

    /**
     * 限定六字段子集；多个秒候选必然产生同分钟内的短间隔。
     * @param source 用户提交的Quartz表达式
     * @return 使用Spring解析后的不可变表达式
     * @throws ApiException 字段、语法、日周或最小间隔不符合固定合同
     */
    public CronExpression parse(String source) {
        String[] fields=source.trim().toUpperCase(Locale.ROOT).split("\\s+");
        validateFields(fields);
        fields[5]=springDayOfWeek(fields[5]);
        try {
            CronExpression expression=CronExpression.parse(String.join(" ",fields));
            requireMinimumInterval(expression);
            return expression;
        } catch (IllegalArgumentException invalid) {
            throw invalid("Cron字段范围或语法不合法");
        }
    }

    /** 校验外部语法，不把Spring额外支持的宏和特殊日规则带入公开合同。 */
    private void validateFields(String[] fields) {
        if (fields.length!=6) throw invalid("Cron必须为秒、分、时、日、月、周六个字段");
        for (int index=0;index<6;index++) {
            String supportedNames=fields[index].replaceAll("JAN|FEB|MAR|APR|MAY|JUN|JUL|AUG|SEP|OCT|NOV|DEC|SUN|MON|TUE|WED|THU|FRI|SAT","");
            if (!FIELD.matcher(fields[index]).matches() || supportedNames.matches(".*[A-Z#].*"))
                throw invalid("Cron暂不支持L、W、#或非法字符");
            if (index!=3 && index!=5 && fields[index].contains("?")) throw invalid("问号仅用于日或周字段");
        }
        if (fields[3].equals("?")==fields[5].equals("?")) throw invalid("日和周必须且只能一个为问号");
    }

    /** Quartz星期数字为1至7；其步长是距离，不能同数字星期一起减一。 */
    private String springDayOfWeek(String field) {
        String[] pieces=field.split(",",-1);
        for (int index=0;index<pieces.length;index++) {
            String[] step=pieces[index].split("/",-1);
            Matcher matcher=DIGITS.matcher(step[0]);
            StringBuilder converted=new StringBuilder();
            while (matcher.find()) {
                int day;
                try { day=Integer.parseInt(matcher.group()); }
                catch (NumberFormatException invalid) { throw invalid("Quartz周字段数字范围为1至7"); }
                if (day<1 || day>7) throw invalid("Quartz周字段数字范围为1至7");
                matcher.appendReplacement(converted,Integer.toString(day-1));
            }
            matcher.appendTail(converted);
            step[0]=converted.toString();
            pieces[index]=String.join("/",step);
        }
        return String.join(",",pieces);
    }

    /** 三个连续候选覆盖起始点落在秒列表中段的边界，不手写Cron取值引擎。 */
    private void requireMinimumInterval(CronExpression expression) {
        LocalDateTime previous=expression.next(LocalDateTime.of(2026,1,1,0,0));
        if (previous==null) throw invalid("Cron没有可用触发时刻");
        for (int index=0;index<2;index++) {
            LocalDateTime next=expression.next(previous);
            if (next==null || Duration.between(previous,next).getSeconds()<60)
                throw invalid("Cron触发间隔不得小于60秒");
            previous=next;
        }
    }

    /** 构造不回显任意输入的固定参数异常。 @return 参数拒绝异常 */
    public static ApiException invalid(String message) {
        return new ApiException("SCHEDULE_INVALID",message,HttpStatus.BAD_REQUEST);
    }
}
