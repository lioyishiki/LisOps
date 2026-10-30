package io.lisops.controlplane.identity.service;

import io.lisops.controlplane.identity.dto.AuthenticationTypes.LoginIdentity;
import io.lisops.controlplane.identity.dto.AuthenticationTypes.LoginResult;
import io.lisops.controlplane.identity.validation.LoginRejected;

/** 定义认证登录、失败计数与会话签发的调用合同，执行与事务由实现承担。 */
public interface AuthenticationService {

    /**
     * 预留限流名额并验证密码，原子保存数据库会话和审计；失败计数按拒绝异常保留。
     *
     * @param request 需要认证的用户名、密码明文和请求来源
     * @return 新签发会话及经当前权限读取形成的认证主体
     * @throws LoginRejected 账户未知、密码错误、账户不可用或仍处于锁定期
     */
    LoginResult login(LoginIdentity request);
}
