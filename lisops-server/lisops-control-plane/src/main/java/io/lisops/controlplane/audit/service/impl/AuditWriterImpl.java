package io.lisops.controlplane.audit.service.impl;

import io.lisops.contracts.EntityId;
import io.lisops.controlplane.audit.dto.AuditEventInsert;
import io.lisops.controlplane.audit.repository.AuditRepository;
import io.lisops.controlplane.audit.service.AuditWriter;
import io.lisops.foundation.http.RequestContext;
import io.lisops.foundation.persistence.id.SnowflakeIds;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** 以业务事务或独立拒绝事务写入只包含标识符的审计事件。 */
@Service("auditWriter")
public class AuditWriterImpl implements AuditWriter {
    private final SnowflakeIds ids;
    private final AuditRepository repository;
    private final Clock clock;

    /**
     * 注入事务仓储与 UTC 时钟，使事件和业务提交使用同一连接权威。
     *
     * @param repository 参与当前业务事务的审计仓储
     * @param clock 统一提供当前时刻的可替换时钟
     * @param ids 使用共享数据库租约的雪花实体发号组件
     */
    public AuditWriterImpl(AuditRepository repository, Clock clock, SnowflakeIds ids) {
        this.ids = ids;
        this.repository = repository;
        this.clock = clock;
    }

    /**
     * 要求现有业务事务，确保成功审计不会脱离业务变更单独提交。
     *
     * @param actorId 审计事件的操作主体标识
     * @param action 需要校验或记录的固定动作权限标识
     * @param target 审计目标的固定资源标识，不包含任意业务文本
     * @param outcome 固定审计结果，限定为 SUCCESS、DENIED 或 FAILURE
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void event(String actorId, String action, String target, String outcome) {
        insert(actorId, action, target, outcome);
    }

    /**
     * 使用独立事务记录拒绝或失败事件，避免调用方回滚抹除证据。
     *
     * @param actorId 审计事件的操作主体标识
     * @param action 需要校验或记录的固定动作权限标识
     * @param target 审计目标的固定资源标识，不包含任意业务文本
     * @param outcome 固定审计结果，限定为 SUCCESS、DENIED 或 FAILURE
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void denied(String actorId, String action, String target, String outcome) {
        insert(actorId, action, target, outcome);
    }

    /**
     * 生成事件标识与微秒时间，绑定请求追踪信息并保存事件内容摘要。
     *
     * @param actorId 审计事件的操作主体标识
     * @param action 需要校验或记录的固定动作权限标识
     * @param target 审计目标的固定资源标识，不包含任意业务文本
     * @param outcome 固定审计结果，限定为 SUCCESS、DENIED 或 FAILURE
     */
    private void insert(String actorId, String action, String target, String outcome) {
        validate(actorId, action, target, outcome);
        EntityId id = new EntityId(ids.generate());
        Instant occurredAt = clock.instant().truncatedTo(ChronoUnit.MICROS);
        RequestContext context = RequestContext.current();
        String traceId = context == null ? UUID.randomUUID().toString().replace("-", "") : context.traceId();
        String requestId = context == null ? UUID.randomUUID().toString() : context.requestId();
        String canonical = String.join("\n", id.toString(), occurredAt.toString(), actorId, action,
                target, outcome, traceId, requestId);
        repository.insert(new AuditEventInsert(id,occurredAt,actorId,action,target,outcome,traceId,requestId,digest(canonical)));
    }

    /**
     * 只允许标识符和固定结果值，防止密码、任意文本等敏感内容进入审计。
     *
     * @param actorId 审计事件的操作主体标识
     * @param action 需要校验或记录的固定动作权限标识
     * @param target 审计目标的固定资源标识，不包含任意业务文本
     * @param outcome 固定审计结果，限定为 SUCCESS、DENIED 或 FAILURE
     * @throws IllegalArgumentException 事件主体、动作、目标或结果不属于安全标识符范围
     */
    private static void validate(String actorId, String action, String target, String outcome) {
        if (!actorId.matches("[a-zA-Z0-9:_-]{1,64}") || !action.matches("[a-zA-Z0-9:_.-]{1,64}")
                || !target.matches("[a-zA-Z0-9:_./-]{1,192}")
                || !Set.of("SUCCESS", "DENIED", "FAILURE").contains(outcome)) {
            throw new IllegalArgumentException("Audit event must contain identifiers and a fixed outcome only");
        }
    }

    /**
     * 计算规范审计内容的 SHA-256 十六进制摘要。
     *
     * @param canonical 按字段顺序和换行组成的规范审计文本
     * @return 规范审计文本的 SHA-256 十六进制摘要
     * @throws IllegalStateException 运行环境不提供必需的 SHA-256 算法
     */
    private static String digest(String canonical) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("SHA-256 is required", unavailable);
        }
    }
}
