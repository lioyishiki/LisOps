package io.lisops.controlplane.metrics.validation;

import java.math.BigDecimal;

/**
 * 精确复现锁定 VM v1.154.1 的单值十进制存储转换，避免将编码损失误报为内容冲突。
 * <p>转换规则改写自 VictoriaMetrics 的 lib/decimal/decimal.go；与上游 Go 实现相比，
 * 本类仅保留有限值转换，并以 Java 实现无符号整数和 Go Pow10 运算顺序。
 * 来源及 Apache-2.0 许可见 THIRD_PARTY_NOTICES.md。
 */
public final class VmValueIdentity {
    private static final double LOG10_OF_2=0.3010299956639811952137388947244930267682;
    private static final double UINT64_LIMIT=0x1.0p64;
    private static final long COMPACT_INTEGER_LIMIT=1L<<55;

    /** 禁止实例化与 VM 版本绑定的纯数值编码器。 */
    private VmValueIdentity() {}

    /**
     * 返回单值经过 VM 十进制编码和解码后的精确 IEEE-754 值，不做误差容忍。
     * 公共块缩放不属于该单值转换；额外变化应由调用方的严格摘要比对拒绝。
     * @param measurement 原始有限观测值
     * @return 未发生额外块缩放时的 VM 预期数值
     * @throws IllegalArgumentException 观测值不是有限数值
     */
    public static double storedValue(double measurement) {
        if (!Double.isFinite(measurement)) throw new IllegalArgumentException("METRIC_VALUE_INVALID");
        if (measurement==0) return 0;
        Decimal encoded=decimal(Math.abs(measurement));
        double coefficient=encoded.coefficient();
        double projected=encoded.exponent()<0 ? coefficient/powerOfTen(-encoded.exponent()) : coefficient*powerOfTen(encoded.exponent());
        return measurement<0 ? -projected : projected;
    }

    /**
     * 分开处理可精确表达的整数，避免整数计数器被小数转换精度截断。
     * @param positive 已校验的正有限观测值
     * @return VM 使用的整数系数与十进制指数
     */
    private static Decimal decimal(double positive) {
        if (positive>=UINT64_LIMIT || Math.rint(positive)!=positive) return fractional(positive);
        long unsigned=positive<Long.MAX_VALUE ? (long)positive : new BigDecimal(positive).toBigInteger().longValue();
        int exponent=0;
        while (Long.compareUnsigned(unsigned,COMPACT_INTEGER_LIMIT)>=0) {
            unsigned=Long.divideUnsigned(unsigned,10); exponent++;
        }
        while (unsigned!=0 && unsigned%10==0) { unsigned/=10; exponent++; }
        return new Decimal(unsigned,exponent);
    }

    /**
     * 保持 VM 先按二进制指数归一、再逐次乘百并截断的运算顺序。
     * @param positive 非整数的正有限观测值
     * @return VM 小数编码，不以十进制四舍五入替代其二进制运算
     */
    private static Decimal fractional(double positive) {
        int exponent=0;
        double precision=positive>1e6 ? 1e15 : 1e12;
        if (positive>1e6 || positive<1e-6) {
            int binaryExponent=Math.max(-1022,Math.min(1023,Math.getExponent(positive)+1));
            exponent=(int)(binaryExponent*LOG10_OF_2);
            positive*=powerOfTen(-exponent);
        }
        while (positive<precision) {
            double integral=Math.floor(positive),fraction=positive-integral;
            if (fraction*precision<integral) { positive=integral; break; }
            if ((1-fraction)*precision<integral) { positive=integral+1; break; }
            positive*=100; exponent-=2;
        }
        long coefficient=(long)positive;
        if (coefficient%10==0) { coefficient/=10; exponent++; }
        return new Decimal(coefficient,exponent);
    }

    /**
     * 复现 Go math.Pow10 的分块乘除，直接 Math.pow 会在部分指数产生不同的末位。
     * @param exponent 十进制整数指数
     * @return 与 Go 运算顺序一致的双精度十次幂
     */
    private static double powerOfTen(int exponent) {
        if (exponent>308) return Double.POSITIVE_INFINITY;
        if (exponent< -323) return 0;
        int magnitude=Math.abs(exponent),block=magnitude/32*32,remainder=magnitude%32;
        double blockPower=BigDecimal.ONE.scaleByPowerOfTen(exponent<0 ? -block : block).doubleValue();
        double remainderPower=BigDecimal.ONE.scaleByPowerOfTen(remainder).doubleValue();
        return exponent<0 ? blockPower/remainderPower : blockPower*remainderPower;
    }

    /**
     * 十进制存储编码，仅存在于当前调用栈。
     * @param coefficient 不超过 VM 整数范围的系数
     * @param exponent 十进制指数
     */
    private record Decimal(long coefficient,int exponent) {}
}
