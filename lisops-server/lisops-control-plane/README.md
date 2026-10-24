# lisops-control-plane

控制角色，拥有数据库迁移、人员身份、角色与动作权限、主机资源授权、资产与单层分组、审计及一次性注册凭证。主机创建不连接设备，状态为 `UNREGISTERED`；真实 WSS、采集与远程任务尚未实现。基础依赖和 AI 合成 RPC 说明见 [后端说明](../README.md)。

使用上级工程的 Maven Wrapper 构建，运行 `target/lisops-control-plane-0.1.0-SNAPSHOT.jar`。启动前通过环境变量注入运行设置，配置项见 [后端说明](../README.md)。

## 身份与浏览器配置

配置由 `application-browser.properties`、`application-recovery.properties`、`application-bootstrap.properties` 分别承载。服务只读取运行环境中的值，仓库不保存真实地址、账户、密码或密钥。

| 环境变量 | 用途 |
| --- | --- |
| `LISOPS_BROWSER_ORIGINS` | 逗号分隔的精确 HTTPS 页面 origin，无路径或通配符 |
| `LISOPS_BROWSER_SERVICE_TOKEN` | gateway 与 control-plane 独立共享的至少 32 字符服务凭据 |
| `LISOPS_BROWSER_LOCAL_LOOPBACK_HTTP` | 默认 false；仅显式回环 HTTP 开发环境允许 true |
| `LISOPS_RECOVERY_DIRECTORY` | 项目和数据库备份之外、受限且不可随数据库回滚的信任目录 |
| `LISOPS_RECOVERY_PUBLIC_KEY`, `LISOPS_RECOVERY_KEY_ID` | Ed25519 X.509 公钥的标准 Base64 与固定 key ID |
| `LISOPS_BOOTSTRAP_USERNAME` | 首次管理员用户名，小写字母/数字开头，3–64 位，允许 `_.-` |
| `LISOPS_BOOTSTRAP_PASSWORD_FILE` | 仅文件所有者可读写的绝对路径；内容为一次性密码，无自动去空格或换行 |

首次管理员密码须满足 12–128 个 Unicode 码点、UTF-8 至多 512 字节。服务用独立随机盐的 Argon2id 存储；初始化成功后删除一次性密码文件。已有账户时不覆盖、不重新创建管理员。恢复旧备份后的管理员重新证明通过独立运维入口执行，不能依赖旧角色或旧密码自助开放。

生产 Cookie 为 `__Host-lisops_session`，Secure、HttpOnly、SameSite=Lax、Path=/、无 Domain。会话绝对 8 小时、空闲 30 分钟，Redis 共享会话与 PostgreSQL 用户、会话、权限和恢复代际共同决定授权；依赖不可读时拒绝业务访问。网关转发会覆盖服务来源上下文，control-plane 直接访问仍重核人员及资源权限。

浏览器先取 `GET /api/v1/auth/login-nonce`，再用登记 Origin、JSON 和一次性预登录 CSRF 提交登录。登录后写操作需会话绑定 `X-CSRF-Token`。用户由有权管理员创建；未提供公开自助注册。管理员同样需要显式主机 grant，分组只组织资产。主机修改/删除携带 version，冲突返回 409。

## 注册凭证

`/api/v1/hosts/{hostId}/registration-credentials` 提供签发和元数据列表；`/{credentialId}` 提供元数据详情与撤销。签发同时校验动作和主机范围，同一主机每分钟最多 10 次。秘密至少 256 位随机熵，绑定单主机和当前恢复代际，600 秒有效，只有首次签发响应带原文；数据库只存摘要。

`RegistrationCredentialConsumer` 是供后续设备注册链调用的事务组件，没有公开的人员消费接口。消费、绑定及成功审计同事务，条件更新保证最多一次成功；不会将主机设为在线。

## 域外恢复运维入口

`RecoveryTool` 不启动 HTTP 服务。使用已构建的控制服务 jar，在受控终端运行：

```powershell
java -Dloader.main=io.lisops.controlplane.recovery.RecoveryTool -cp target/lisops-control-plane-0.1.0-SNAPSHOT.jar org.springframework.boot.loader.launch.PropertiesLauncher keygen $env:LISOPS_RECOVERY_SIGNING_KEY_FILE
java -Dloader.main=io.lisops.controlplane.recovery.RecoveryTool -cp target/lisops-control-plane-0.1.0-SNAPSHOT.jar org.springframework.boot.loader.launch.PropertiesLauncher activate $env:LISOPS_RECOVERY_MANIFEST_FILE
```

`keygen` 仅输出公钥，私钥写入指定的受限文件，不允许覆盖已有文件。私钥保留在独立操作者介质，通过 `LISOPS_RECOVERY_SIGNING_KEY_FILE` 注入；应用进程只读公钥及当前签名材料，不挂载私钥。运维入口另外需要受控迁移数据库配置。

操作者准备的 JSON 清单包含 `schemaVersion=1`、标准 UUID `manifestId`、全新 32 随机字节的 Base64URL `recoveryGeneration`、递增 `revision`、`previousManifestSha256`、`businessOpen`、`signingKeyId`、`backupId`/`backupSha256`、`databaseInstanceId`、`epochHighWaterH`/`epochCoverage`、不同的 `operator`/`reviewer`、`createdAt`/`expiresAt`，激活有效窗口不超过 5 分钟。`accounts`、`roles`、`hostGrants` 各项必须有当前状态证明 `evidenceSha256`，角色须列明准确动作，账户须列明准确角色，grant 须绑定准确主机和用户或角色。首次空身份库可以使用三个空数组；运行账户的创建仍由一次性管理员初始化完成。

恢复先激活 `businessOpen=false` 的全新代际。旧账户默认禁用，旧会话与旧注册凭证永久失效。根据关闭清单逐账户执行 `reprove-user <userId>`，新密码只由 `LISOPS_RECOVERY_REPROVE_PASSWORD` 运行时注入；该入口重建被证明的角色/动作与主机授权并写事务审计。全部范围证明完成后，使用相同代际、相同范围、新 nonce、新 revision 和新鲜窗口的开放清单再次 `activate`，开放检查会核对数据库准确范围。

签名 current 与 ledger 更新中断时业务保持隔离；保留的签名材料可用 `resume <manifestId>` 完成当前中断激活。只能恢复已经成为 current 的那一组材料，不能用历史 nonce 或代际回退。信任目录含单调历史，必须独立保管；当前上限为 4096 次激活，触限拒绝继续写入，需受控更换信任材料。该入口只建立身份与资产恢复基础，不代表任务、探针 epoch 或多主机灾备已验证。

## 针对性测试

单元测试由 `./mvnw test` 执行。真实 PostgreSQL/Redis 测试放在 `*IntegrationTest`，使用独立测试库和环境命名空间；需注入 `LISOPS_TEST_DB_URL/USERNAME/PASSWORD`、`LISOPS_TEST_DB_MIGRATION_USERNAME/PASSWORD`、`LISOPS_TEST_REDIS_HOST/PORT/PASSWORD`。迁移账户拥有测试库和 schema，应用账户不具有 DDL 或审计修改权限。测试创建的 schema 会清理，运行账户与迁移账户必须不同。
