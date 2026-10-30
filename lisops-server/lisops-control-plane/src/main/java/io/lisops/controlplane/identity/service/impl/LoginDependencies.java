package io.lisops.controlplane.identity.service.impl;

import io.lisops.controlplane.audit.service.AuditWriter;
import io.lisops.foundation.security.BrowserSessions;
import io.lisops.foundation.security.TrustedRecovery;
import java.time.Clock;
import org.springframework.stereotype.Component;

/**
 * 聚合登录流程共同使用的恢复权威、会话、审计和时钟依赖。
 *
 * @param recovery 提供已验证签名清单与当前代际的恢复权威
 * @param sessions 处理 Redis 会话、Cookie 和 CSRF 校验的组件
 * @param audit 写入固定标识符事件的事务审计服务
 * @param clock 统一提供当前时刻的可替换时钟
 */
@Component
public record LoginDependencies(TrustedRecovery recovery, BrowserSessions sessions, AuditWriter audit, Clock clock) {}
