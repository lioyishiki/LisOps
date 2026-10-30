package io.lisops.controlplane.alerts.validation;

/**
 * 保存连续窗口的起点和点数；时间长度与最小点数必须同时满足。
 * @param startedAt 连续满足条件的首个有效点毫秒时间，空窗口为零
 * @param points 当前连续有效点数，空窗口为零
 */
public record ThresholdWindow(long startedAt, int points) {
    /**
     * 在30秒缺口上界内累积；不满足比较或发生缺口立即重置。
     * @param observedAt 新有效点的毫秒时间
     * @param previousAt 前一有效点的毫秒时间
     * @param matches 当前点是否满足比较
     * @return 下一连续窗口
     */
    public ThresholdWindow advance(long observedAt, long previousAt, boolean matches) {
        if (!matches) return new ThresholdWindow(0,0);
        if (points == 0 || observedAt-previousAt>30000) return new ThresholdWindow(observedAt,1);
        return new ThresholdWindow(startedAt,points+1);
    }
    /**
     * 判断是否完整覆盖三分钟且至少13点。
     * @param observedAt 当前点时间
     * @return 触发窗口是否成立
     */
    public boolean triggered(long observedAt) { return points>=13 && observedAt-startedAt>=180000; }
    /**
     * 判断是否完整覆盖两分钟且至少9点。
     * @param observedAt 当前点时间
     * @return 恢复窗口是否成立
     */
    public boolean recovered(long observedAt) { return points>=9 && observedAt-startedAt>=120000; }
}
