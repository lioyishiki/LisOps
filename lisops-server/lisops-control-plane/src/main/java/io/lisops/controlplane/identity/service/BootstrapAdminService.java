package io.lisops.controlplane.identity.service;

/** 定义首位管理员的受控初始化的调用合同，执行与事务由实现承担。 */
public interface BootstrapAdminService {

    /**
     * 仅当用户表完全为空时允许执行首次管理员初始化。
     *
     * @return 用户表完全为空、允许创建首位管理员时为 true
     */
    boolean requiresInitialization();

    /**
     * 以事务级锁串行化初始化，防止多实例重复创建首位管理员或覆盖已有账户。
     *
     * @param username 符合平台账户编码约束的用户名
     * @param password 待按密码策略校验或验证的密码明文，禁止记录日志
     * @return 本事务实际创建首位管理员时为 true；已有账户时为 false 且不覆盖原账户
     * @throws IllegalArgumentException 首次管理员用户名不符合平台编码约束
     */
    boolean initialize(String username, String password);
}
