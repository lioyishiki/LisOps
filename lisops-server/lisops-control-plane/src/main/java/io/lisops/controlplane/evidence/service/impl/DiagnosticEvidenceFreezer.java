package io.lisops.controlplane.evidence.service.impl;

import io.lisops.contracts.EntityId;
import io.lisops.controlplane.evidence.dto.DiagnosticSource;
import io.lisops.controlplane.evidence.dto.EvidenceTypes;
import io.lisops.controlplane.evidence.mapper.EvidenceAuthorizationMapper;
import io.lisops.controlplane.evidence.service.EvidenceService;
import io.lisops.controlplane.identity.service.SecurityAccess;
import io.lisops.foundation.http.ApiException;
import java.time.Clock;
import java.time.Instant;
import java.util.Set;
import java.util.UUID;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;

/** 冻结前统一读取当前权限版本和平台接收时刻，来源组件不能自报授权快照。 */
@Component
public class DiagnosticEvidenceFreezer {
    private final SecurityAccess access;
    private final EvidenceAuthorizationMapper mapper;
    private final Clock clock;
    private final EvidenceService evidence;

    /**
     * 注入实时权限与私有归档边界。
     * @param access 当前用户和资源权限
     * @param mapper 权限版本权威
     * @param clock 平台接收时间
     * @param evidence 不可变证据归档
     */
    public DiagnosticEvidenceFreezer(SecurityAccess access,EvidenceAuthorizationMapper mapper,Clock clock,EvidenceService evidence) {
        this.access=access; this.mapper=mapper; this.clock=clock; this.evidence=evidence;
    }

    /**
     * 在任何实际来源调用前检查证据和主机权限。
     * @param hostId 请求主机
     * @throws ApiException 当前会话、证据读取动作或目标主机授权无效
     * @throws DataAccessException 读取实时授权、权限版本或提交证据索引失败
     */
    public void requireAccess(EntityId hostId) { access.requireAction("evidence:read"); access.requireHost(hostId); }

    /**
     * 完成真实读取后冻结来源和引用，不接受HTTP伪造的证据内容。
     * @param source 真实来源读取结果
     * @return 完成对象及索引提交的引用
     * @throws ApiException 当前证据读取动作或目标主机授权无效，或归档被拒绝
     * @throws DataAccessException 读取实时授权、权限版本或提交证据索引失败
     * @throws IllegalStateException 来源内容无法编码，或归档预留已到期或被替换
     */
    EvidenceTypes.QueryResult freeze(DiagnosticSource source) {
        requireAccess(source.hostId()); Instant now=clock.instant(); var principal=access.current();
        long permissionVersion=mapper.permissionVersion(principal.userId());
        var response=new EvidenceTypes.Response(source.hostId(),source.agentId(),0,UUID.randomUUID(),source.type(),EvidenceTypes.Status.AVAILABLE,"OK",now,now,source.name(),
                source.content().path("truncated").asBoolean(false),Set.of("GOOD"),source.content());
        return new EvidenceTypes.QueryResult("AVAILABLE","OK",evidence.freeze(response,new EvidenceTypes.Window(source.from(),source.to(),permissionVersion)));
    }
}
