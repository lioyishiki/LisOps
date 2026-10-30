package io.lisops.contracts;

/**
 * 数据库实体的正有符号 64 位雪花身份，与随机令牌和请求关联身份分开建模。
 *
 * @param value 数据库使用的正有符号 64 位雪花整数
 */
public record EntityId(long value) implements Comparable<EntityId>, java.io.Serializable {
    @java.io.Serial
    private static final long serialVersionUID = 1L;
    private static final java.util.regex.Pattern DECIMAL = java.util.regex.Pattern.compile("[1-9][0-9]{0,18}");

    /**
     * 仅接受标准雪花布局可以表示的正有符号 64 位整数。
     *
     * @param value 实体的雪花 ID 数值
     * @throws IllegalArgumentException 数值不是正整数
     */
    public EntityId {
        if (value <= 0) throw new IllegalArgumentException("Entity ID must be positive");
    }

    /**
     * 按标准十进制文本读取，不接受符号、空白、前导零、小数和指数形式。
     *
     * @param text 跨进程或 HTTP 边界中的十进制字符串
     * @return 精确保存每一位数字的实体身份
     * @throws IllegalArgumentException 文本格式错误或超出正有符号 64 位整数范围
     */
    public static EntityId parse(String text) {
        if (text == null || !DECIMAL.matcher(text).matches()) {
            throw new IllegalArgumentException("Entity ID must be canonical positive decimal text");
        }
        return new EntityId(Long.parseLong(text));
    }

    /**
     * 按正整数比较实体身份；业务时间排序应使用专用时间字段。
     *
     * @param other 需要比较的另一个实体身份
     * @return 当前值较小为负，相等为零，较大为正
     */
    @Override public int compareTo(EntityId other) { return Long.compare(value, other.value); }

    /** @return 不丢失精度、无前导零的十进制字符串 */
    @Override public String toString() { return Long.toString(value); }
}
