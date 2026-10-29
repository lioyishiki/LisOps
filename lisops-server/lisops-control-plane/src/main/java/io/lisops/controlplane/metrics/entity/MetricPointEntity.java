package io.lisops.controlplane.metrics.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import io.lisops.contracts.EntityId;
import java.time.Instant;

/**
 * 映射指标精确身份表，普通新增和物理清理由 MyBatis-Plus 生成，始终不保存指标数值。
 * @param pointKey 精确点摘要主键
 * @param seriesKey 系列摘要键
 * @param canonicalLabels 规范标签
 * @param collectedAt 原始采样毫秒
 * @param contentHash 原始内容摘要
 * @param hostId 首次绑定主机
 * @param agentId 首次绑定探针
 * @param recoveryGeneration 首次恢复代际
 * @param credentialVersion 首次凭据版本
 * @param firstReceivedAt 数据库首次接收时刻
 * @param storageHash VM 编码摘要
 */
@TableName("metric_point_keys")
public record MetricPointEntity(@TableId(value="point_key",type=IdType.INPUT) String pointKey,String seriesKey,
        String canonicalLabels,Long collectedAt,String contentHash,EntityId hostId,EntityId agentId,String recoveryGeneration,
        Long credentialVersion,Instant firstReceivedAt,String storageHash) {}
