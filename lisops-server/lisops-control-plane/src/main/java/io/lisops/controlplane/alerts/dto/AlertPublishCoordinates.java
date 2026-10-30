package io.lisops.controlplane.alerts.dto;

import java.util.UUID;

/**
 * 发送前保存的实际通道坐标；序号零只表示尚未获得可发送通道。
 *
 * @param generation 独占发布通道的本次生命周期标识
 * @param sequence 原生通道实际下一发布序号
 */
public record AlertPublishCoordinates(UUID generation, long sequence) {}
