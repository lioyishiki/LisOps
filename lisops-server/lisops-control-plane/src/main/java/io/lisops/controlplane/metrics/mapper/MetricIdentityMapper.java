package io.lisops.controlplane.metrics.mapper;

import io.lisops.contracts.EntityId;
import io.lisops.foundation.metrics.MetricTypes;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** 查询并锁定指标接收绑定的主机、探针及具体凭据连接权威。 */
@Mapper
public interface MetricIdentityMapper {
    /**
     * 核对当前凭据版本和具体连接身份。
     * @param request 可信连接上下文
     * @return 数据库统计或受限函数返回的当前值
     */
    int countCurrent(@Param("request") MetricTypes.Ingest request);

    /**
     * 检查未撤销探针与有效主机绑定。
     * @param hostId 已授权主机
     * @param agentId 已绑定探针
     * @param generation 当前签名恢复代际
     * @return 数据库统计或受限函数返回的当前值
     */
    int countActive(@Param("hostId") EntityId hostId, @Param("agentId") EntityId agentId, @Param("generation") String generation);

    /**
     * 共享锁定首次绑定的有效探针与主机。
     * @param hostId 已授权主机
     * @param agentId 已绑定探针
     * @param credentialVersion 首次接收凭据版本
     * @param generation 首次恢复代际
     * @return 匹配的当前结果；未命中时为空列表
     */
    List<EntityId> lockActive(@Param("hostId") EntityId hostId, @Param("agentId") EntityId agentId, @Param("credentialVersion") long credentialVersion, @Param("generation") String generation);
}
