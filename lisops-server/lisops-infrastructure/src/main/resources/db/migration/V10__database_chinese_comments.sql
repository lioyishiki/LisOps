-- 统一数据库中文备注；业务结构版本仍为9，Flyway独立记录本备注迁移。
-- 实体关联由应用事务负责，本迁移不建立物理外键，也不修改业务数据或约束。
DO $$ BEGIN
    EXECUTE format('COMMENT ON SCHEMA %I IS %L',current_schema(),'LisOps业务schema；实体键为正BIGINT雪花，外部使用规范十进制字符串；逻辑关系由应用事务校验及显式清理，不建立物理外键');
END $$;

COMMENT ON TABLE foundation_schema_metadata IS '业务结构版本单例；singleton_id固定为1；Flyway另行管理迁移历史，备注迁移不改变业务版本9';
COMMENT ON COLUMN foundation_schema_metadata.singleton_id IS '版本元数据固定单例键，只允许整数1';
COMMENT ON COLUMN foundation_schema_metadata.schema_version IS '业务结构合同版本文本；当前为9，数据库备注迁移由Flyway单独追踪';
COMMENT ON COLUMN foundation_schema_metadata.installed_at IS '首次安装业务schema的绝对时刻';

COMMENT ON TABLE foundation_records IS '基础持久化验证实体；显式正BIGINT雪花主键与乐观锁版本，供基础设施用例验证';
COMMENT ON COLUMN foundation_records.id IS '正BIGINT雪花实体主键；由官方CosId显式供号，对外传输规范正十进制字符串';
COMMENT ON COLUMN foundation_records.label IS '基础实体标签文本，用于持久化验证';
COMMENT ON COLUMN foundation_records.version IS '乐观锁或配置版本计数器，用于并发更新检测，不是实体ID';

COMMENT ON TABLE foundation_events IS '基础消息幂等账本；自然事件标识去重，保存消息正文与接收时刻';
COMMENT ON COLUMN foundation_events.event_id IS '调用方提供的自然消息或事件幂等标识文本，不是雪花实体ID';
COMMENT ON COLUMN foundation_events.payload IS '原始事件正文文本，按消息合同处理且不作为实体外键';
COMMENT ON COLUMN foundation_events.received_at IS '服务端接收的绝对时刻，带时区时间';

COMMENT ON TABLE iam_users IS '用户身份与认证状态；用户雪花主键，软删除保留历史引用，权限和认证版本分别失效授权与会话';
COMMENT ON COLUMN iam_users.id IS '正BIGINT雪花实体主键；由官方CosId显式供号，对外传输规范正十进制字符串';
COMMENT ON COLUMN iam_users.username IS '唯一登录名；3至64位小写字母数字及下划线点连字符，首字符为字母或数字';
COMMENT ON COLUMN iam_users.password_hash IS 'Argon2id v19编码密码哈希，包含算法参数与盐，不保存明文密码';
COMMENT ON COLUMN iam_users.enabled IS '是否允许登录；false表示账号已停用';
COMMENT ON COLUMN iam_users.permission_version IS '用户权限的非负版本计数器；变更后使旧授权缓存失效';
COMMENT ON COLUMN iam_users.authentication_version IS '用户认证状态的非负版本计数器；变更后使旧会话失效';
COMMENT ON COLUMN iam_users.recovery_generation IS '恢复信任代际的高熵文本；需与当前受信任代际完全一致，不是雪花实体ID';
COMMENT ON COLUMN iam_users.login_failures IS '累计登录失败次数，非负整数';
COMMENT ON COLUMN iam_users.locked_until IS '登录失败保护锁定截止的绝对时刻；为空表示无锁定';
COMMENT ON COLUMN iam_users.deleted_at IS '软删除或清理完成的绝对时刻；为空表示尚未删除';
COMMENT ON COLUMN iam_users.created_at IS '记录创建的绝对时刻，带时区时间';
COMMENT ON COLUMN iam_users.updated_at IS '最近一次业务更新的绝对时刻，带时区时间';

COMMENT ON TABLE iam_sessions IS '数据库浏览器会话账本；雪花实体主键与随机UUID会话安全标识分离，Redis会话仍需数据库状态裁决';
COMMENT ON COLUMN iam_sessions.session_id IS '浏览器会话安全随机UUID，唯一；用于会话与CSRF关联，不是雪花实体主键';
COMMENT ON COLUMN iam_sessions.user_id IS '关联用户的正BIGINT雪花身份；逻辑关联iam_users(id)，由应用事务校验及清理，不建立物理外键';
COMMENT ON COLUMN iam_sessions.recovery_generation IS '恢复信任代际的高熵文本；需与当前受信任代际完全一致，不是雪花实体ID';
COMMENT ON COLUMN iam_sessions.authentication_version IS '用户认证状态的非负版本计数器；变更后使旧会话失效';
COMMENT ON COLUMN iam_sessions.created_at IS '记录创建的绝对时刻，带时区时间';
COMMENT ON COLUMN iam_sessions.expires_at IS '会话过期绝对时刻，必须晚于created_at';
COMMENT ON COLUMN iam_sessions.revoked_at IS '凭据或会话被撤销的绝对时刻；为空表示尚未撤销';
COMMENT ON COLUMN iam_sessions.id IS '正BIGINT雪花实体主键；由官方CosId显式供号，对外传输规范正十进制字符串';

COMMENT ON TABLE iam_roles IS '角色与内置角色定义；正BIGINT雪花主键；内置角色安装时使用保留节点1023，业务角色由官方CosId发号';
COMMENT ON COLUMN iam_roles.id IS '角色正BIGINT雪花主键；三个内置角色由安装迁移在保留节点1023供号，新增角色由官方CosId供号';
COMMENT ON COLUMN iam_roles.code IS '全局唯一角色代码文本，如ADMIN、OPERATOR、VIEWER';
COMMENT ON COLUMN iam_roles.name IS '业务显示名称文本';
COMMENT ON COLUMN iam_roles.builtin IS '是否为标准内置角色；业务层限制内置角色的修改和删除';
COMMENT ON COLUMN iam_roles.created_at IS '记录创建的绝对时刻，带时区时间';
COMMENT ON COLUMN iam_roles.updated_at IS '最近一次业务更新的绝对时刻，带时区时间';

COMMENT ON TABLE iam_user_roles IS '用户与角色逻辑关联；组合主键去重，应用事务负责父实体检查和用户删除时显式清理，无物理外键';
COMMENT ON COLUMN iam_user_roles.user_id IS '关联用户的正BIGINT雪花身份；逻辑关联iam_users(id)，由应用事务校验及清理，不建立物理外键';
COMMENT ON COLUMN iam_user_roles.role_id IS '关联角色的正BIGINT雪花身份；逻辑关联iam_roles(id)，由应用事务校验及清理，不建立物理外键';

COMMENT ON TABLE iam_role_actions IS '角色动作授权集合；角色雪花键与动作组成主键，角色删除时由应用显式清理，无数据库级联';
COMMENT ON COLUMN iam_role_actions.role_id IS '关联角色的正BIGINT雪花身份；逻辑关联iam_roles(id)，由应用事务校验及清理，不建立物理外键';
COMMENT ON COLUMN iam_role_actions.action IS '角色允许执行的有限动作代码，如host:read、identity:manage、metric:write、alert:acknowledge；以CHECK白名单为准';

COMMENT ON TABLE host_groups IS '主机分组实体；名称唯一、乐观锁更新；删除需由应用事务确认没有有效成员';
COMMENT ON COLUMN host_groups.id IS '正BIGINT雪花实体主键；由官方CosId显式供号，对外传输规范正十进制字符串';
COMMENT ON COLUMN host_groups.name IS '业务显示名称文本';
COMMENT ON COLUMN host_groups.version IS '乐观锁或配置版本计数器，用于并发更新检测，不是实体ID';
COMMENT ON COLUMN host_groups.created_at IS '记录创建的绝对时刻，带时区时间';
COMMENT ON COLUMN host_groups.updated_at IS '最近一次业务更新的绝对时刻，带时区时间';

COMMENT ON TABLE hosts IS '主机资产与注册状态；正BIGINT雪花主键，逻辑分组关联；软删除保留审计和历史引用';
COMMENT ON COLUMN hosts.id IS '正BIGINT雪花实体主键；由官方CosId显式供号，对外传输规范正十进制字符串';
COMMENT ON COLUMN hosts.identifier IS '全局唯一的主机业务标识文本，非雪花实体主键';
COMMENT ON COLUMN hosts.name IS '业务显示名称文本';
COMMENT ON COLUMN hosts.address IS '主机IP或DNS地址文本，服务层校验地址格式';
COMMENT ON COLUMN hosts.description IS '主机说明文本，空字符串表示未填写';
COMMENT ON COLUMN hosts.platform IS '主机或探针平台；LINUX或WINDOWS';
COMMENT ON COLUMN hosts.registration_status IS '注册状态；UNREGISTERED未注册或REGISTERED已注册';
COMMENT ON COLUMN hosts.group_id IS '可空主机分组雪花身份；空值表示未分组；逻辑关联host_groups(id)，由应用事务校验及清理，不建立物理外键';
COMMENT ON COLUMN hosts.version IS '乐观锁或配置版本计数器，用于并发更新检测，不是实体ID';
COMMENT ON COLUMN hosts.deleted_at IS '软删除或清理完成的绝对时刻；为空表示尚未删除';
COMMENT ON COLUMN hosts.created_at IS '记录创建的绝对时刻，带时区时间';
COMMENT ON COLUMN hosts.updated_at IS '最近一次业务更新的绝对时刻，带时区时间';

COMMENT ON TABLE host_grants IS '主机对用户或角色的授权；两类授权对象必须且只能选择一个，恢复代际参与授权有效性裁决';
COMMENT ON COLUMN host_grants.id IS '正BIGINT雪花实体主键；由官方CosId显式供号，对外传输规范正十进制字符串';
COMMENT ON COLUMN host_grants.host_id IS '所属主机的正BIGINT雪花身份；逻辑关联hosts(id)，由应用事务校验及清理，不建立物理外键';
COMMENT ON COLUMN host_grants.user_id IS '授权目标用户雪花身份；与role_id必须且只能有一个非空；逻辑关联iam_users(id)，由应用事务校验及清理，不建立物理外键；允许为空';
COMMENT ON COLUMN host_grants.role_id IS '授权目标角色雪花身份；与user_id必须且只能有一个非空；逻辑关联iam_roles(id)，由应用事务校验及清理，不建立物理外键；允许为空';
COMMENT ON COLUMN host_grants.recovery_generation IS '恢复信任代际的高熵文本；需与当前受信任代际完全一致，不是雪花实体ID';
COMMENT ON COLUMN host_grants.created_by IS '执行授权创建的用户雪花身份，保留操作主体逻辑引用；逻辑关联iam_users(id)，由应用事务校验及清理，不建立物理外键';
COMMENT ON COLUMN host_grants.created_at IS '记录创建的绝对时刻，带时区时间';

COMMENT ON TABLE audit_events IS '追加式安全审计；保存行为与摘要，运行身份不得更新、删除或清空，实体主键为正BIGINT雪花';
COMMENT ON COLUMN audit_events.id IS '正BIGINT雪花实体主键；由官方CosId显式供号，对外传输规范正十进制字符串';
COMMENT ON COLUMN audit_events.occurred_at IS '业务事实发生的绝对时刻，带时区时间';
COMMENT ON COLUMN audit_events.actor_id IS '规范十进制用户雪花身份或明确的系统主体文本，如anonymous；并非统一数值外键';
COMMENT ON COLUMN audit_events.action IS '安全审计动作代码文本，表示被执行或拒绝的操作';
COMMENT ON COLUMN audit_events.target IS '动作对应资源标识或路径文本；其中实体段使用规范十进制雪花身份';
COMMENT ON COLUMN audit_events.outcome IS '操作结果；SUCCESS成功、DENIED拒绝或FAILURE失败';
COMMENT ON COLUMN audit_events.trace_id IS '链路追踪标识文本，用于跨服务关联，不是雪花实体ID';
COMMENT ON COLUMN audit_events.request_id IS '请求追踪标识文本，用于定位单次调用，不是雪花实体ID';
COMMENT ON COLUMN audit_events.event_hash IS '规范审计材料的64字符小写十六进制SHA-256摘要，用于完整性校验';

COMMENT ON TABLE registration_credentials IS '十分钟一次性主机注册凭据；只存秘密摘要，ISSUED可进入终态，终态和签发元数据不可变';
COMMENT ON COLUMN registration_credentials.id IS '正BIGINT雪花实体主键；由官方CosId显式供号，对外传输规范正十进制字符串';
COMMENT ON COLUMN registration_credentials.host_id IS '所属主机的正BIGINT雪花身份；逻辑关联hosts(id)，由应用事务校验及清理，不建立物理外键';
COMMENT ON COLUMN registration_credentials.secret_digest IS '凭据秘密的64字符小写十六进制SHA-256摘要；不保存原始秘密';
COMMENT ON COLUMN registration_credentials.recovery_generation IS '恢复信任代际的高熵文本；需与当前受信任代际完全一致，不是雪花实体ID';
COMMENT ON COLUMN registration_credentials.status IS '一次性注册凭据状态；ISSUED可用，CONSUMED已消费、REVOKED已撤销、EXPIRED已过期均为终态';
COMMENT ON COLUMN registration_credentials.issued_by IS '签发注册凭据的用户雪花身份；逻辑关联iam_users(id)，由应用事务校验及清理，不建立物理外键';
COMMENT ON COLUMN registration_credentials.issued_at IS '注册凭据签发的绝对时刻';
COMMENT ON COLUMN registration_credentials.expires_at IS '凭据到期绝对时刻，严格等于签发后10分钟';
COMMENT ON COLUMN registration_credentials.consumed_at IS '成功消费的绝对时刻；只在CONSUMED状态非空且位于有效期内；允许为空';
COMMENT ON COLUMN registration_credentials.revoked_at IS '凭据或会话被撤销的绝对时刻；为空表示尚未撤销';

COMMENT ON TABLE registration_bindings IS '注册凭据与主机的唯一绑定；应用事务核对凭据与主机组合，凭据只能消费绑定一次';
COMMENT ON COLUMN registration_bindings.id IS '正BIGINT雪花实体主键；由官方CosId显式供号，对外传输规范正十进制字符串';
COMMENT ON COLUMN registration_bindings.credential_id IS '关联一次性注册凭据的正BIGINT雪花身份；逻辑关联registration_credentials(id)、registration_credentials(id,host_id)，由应用事务校验及清理，不建立物理外键';
COMMENT ON COLUMN registration_bindings.host_id IS '所属主机的正BIGINT雪花身份；逻辑关联hosts(id)、registration_credentials(id,host_id)，由应用事务校验及清理，不建立物理外键';
COMMENT ON COLUMN registration_bindings.recovery_generation IS '恢复信任代际的高熵文本；需与当前受信任代际完全一致，不是雪花实体ID';
COMMENT ON COLUMN registration_bindings.bound_at IS '凭据与主机完成绑定的绝对时刻';

COMMENT ON TABLE agents IS '探针身份、凭据版本和在线状态；正BIGINT雪花主键，主机与注册绑定由应用事务逻辑校验';
COMMENT ON COLUMN agents.id IS '正BIGINT雪花实体主键；由官方CosId显式供号，对外传输规范正十进制字符串';
COMMENT ON COLUMN agents.host_id IS '所属主机的正BIGINT雪花身份；逻辑关联hosts(id)，由应用事务校验及清理，不建立物理外键';
COMMENT ON COLUMN agents.binding_id IS '关联注册绑定的正BIGINT雪花身份；逻辑关联registration_bindings(id)，由应用事务校验及清理，不建立物理外键';
COMMENT ON COLUMN agents.name IS '业务显示名称文本';
COMMENT ON COLUMN agents.platform IS '主机或探针平台；LINUX或WINDOWS';
COMMENT ON COLUMN agents.capabilities IS '服务端认可并可用于授权的有限探针能力集合';
COMMENT ON COLUMN agents.declared_capabilities IS '探针声明的能力集合；声明不等于服务端已授权';
COMMENT ON COLUMN agents.hostname IS '探针上报的操作系统主机名文本；允许为空';
COMMENT ON COLUMN agents.agent_version IS '探针上报的软件版本文本；允许为空';
COMMENT ON COLUMN agents.secret_digest IS '凭据秘密的64字符小写十六进制SHA-256摘要；不保存原始秘密';
COMMENT ON COLUMN agents.credential_version IS '探针凭据正版本计数器；用于撤销旧凭据和连接，非雪花实体ID';
COMMENT ON COLUMN agents.recovery_generation IS '恢复信任代际的高熵文本；需与当前受信任代际完全一致，不是雪花实体ID';
COMMENT ON COLUMN agents.status IS '探针状态；ONLINE在线、OFFLINE离线或REVOKED已撤销';
COMMENT ON COLUMN agents.connection_epoch IS '当前连接代次；0表示尚未分配，有效代次不超过9007199254740991';
COMMENT ON COLUMN agents.gateway_id IS '连接所属网关实例标识文本，非业务雪花实体ID；允许为空';
COMMENT ON COLUMN agents.connection_id IS '网关连接标识文本，配合网关身份与连接代次精确核验路由；允许为空';
COMMENT ON COLUMN agents.connection_credential_version IS '建立当前连接时核验的凭据版本计数器；允许为空';
COMMENT ON COLUMN agents.last_valid_heartbeat_at IS '最近通过身份、连接代次及协议校验的心跳接收绝对时刻；允许为空';
COMMENT ON COLUMN agents.disconnect_reason IS '离线或断开原因代码文本，初始为NEVER_CONNECTED';
COMMENT ON COLUMN agents.revoked_at IS '凭据或会话被撤销的绝对时刻；为空表示尚未撤销';
COMMENT ON COLUMN agents.created_at IS '记录创建的绝对时刻，带时区时间';
COMMENT ON COLUMN agents.updated_at IS '最近一次业务更新的绝对时刻，带时区时间';

COMMENT ON TABLE agent_epoch_allocator IS '连接代次全局高水位单例；固定键1，代次为安全整数计数器而非雪花实体ID';
COMMENT ON COLUMN agent_epoch_allocator.singleton_id IS '全局连接代次分配器固定单例键，只允许整数1';
COMMENT ON COLUMN agent_epoch_allocator.high_water IS '已分配连接代次高水位；范围0至9007199254740991，不得回退，不是雪花ID';

COMMENT ON TABLE agent_epoch_allocations IS '连接代次幂等申请账本；随机请求UUID去重，epoch全局唯一，探针为逻辑引用';
COMMENT ON COLUMN agent_epoch_allocations.request_id IS '连接代次申请的随机UUID幂等标识，不是雪花实体ID';
COMMENT ON COLUMN agent_epoch_allocations.agent_id IS '所属探针的正BIGINT雪花身份；逻辑关联agents(id)，由应用事务校验及清理，不建立物理外键';
COMMENT ON COLUMN agent_epoch_allocations.gateway_id IS '连接所属网关实例标识文本，非业务雪花实体ID';
COMMENT ON COLUMN agent_epoch_allocations.connection_id IS '网关连接标识文本，配合网关身份与连接代次精确核验路由';
COMMENT ON COLUMN agent_epoch_allocations.recovery_generation IS '恢复信任代际的高熵文本；需与当前受信任代际完全一致，不是雪花实体ID';
COMMENT ON COLUMN agent_epoch_allocations.epoch IS '此次申请分配的全局唯一正连接代次，范围1至9007199254740991';
COMMENT ON COLUMN agent_epoch_allocations.created_at IS '记录创建的绝对时刻，带时区时间';

COMMENT ON TABLE agent_presence_outbox IS '探针在线状态可靠发布箱；雪花事件主键，状态变化与业务事务提交，发布成功后标记时间';
COMMENT ON COLUMN agent_presence_outbox.id IS '正BIGINT雪花实体主键；由官方CosId显式供号，对外传输规范正十进制字符串';
COMMENT ON COLUMN agent_presence_outbox.agent_id IS '所属探针的正BIGINT雪花身份；逻辑关联agents(id)，由应用事务校验及清理，不建立物理外键';
COMMENT ON COLUMN agent_presence_outbox.connection_epoch IS '连接代次计数器；用于拒绝旧连接消息，非雪花实体ID';
COMMENT ON COLUMN agent_presence_outbox.status IS '本次状态事实；ONLINE在线、OFFLINE离线或REVOKED已撤销';
COMMENT ON COLUMN agent_presence_outbox.reason IS '产生本次在线状态变化的有限原因代码';
COMMENT ON COLUMN agent_presence_outbox.occurred_at IS '业务事实发生的绝对时刻，带时区时间';
COMMENT ON COLUMN agent_presence_outbox.published_at IS '成功发布后的绝对时刻；为空表示尚未发布完成';

COMMENT ON TABLE metric_dimension_registrations IS '主机探针可用指标维度登记；每探针的mount/device别名映射到规范目标与设备身份';
COMMENT ON COLUMN metric_dimension_registrations.host_id IS '所属主机的正BIGINT雪花身份；逻辑关联hosts(id)，由应用事务校验及清理，不建立物理外键';
COMMENT ON COLUMN metric_dimension_registrations.agent_id IS '所属探针的正BIGINT雪花身份；逻辑关联agents(id)，由应用事务校验及清理，不建立物理外键';
COMMENT ON COLUMN metric_dimension_registrations.dimension IS '指标维度类型；mount表示挂载点，device表示网络设备';
COMMENT ON COLUMN metric_dimension_registrations.alias IS '每探针维度内唯一别名；小写字母开头，随后为小写字母数字下划线，最长64位';
COMMENT ON COLUMN metric_dimension_registrations.canonical_target IS '别名对应的规范采集目标，如挂载路径或网卡名称';
COMMENT ON COLUMN metric_dimension_registrations.device_identity IS '用于识别设备是否被替换的稳定设备身份文本';
COMMENT ON COLUMN metric_dimension_registrations.filesystem_bytes IS '登记时文件系统容量，单位字节；非空时必须为正数；允许为空';
COMMENT ON COLUMN metric_dimension_registrations.registered_at IS '最近登记该维度的绝对时刻';

COMMENT ON TABLE metric_series_registry IS '指标序列身份登记；自然SHA-256摘要主键，保存标签和保留边界；不保存指标数值';
COMMENT ON COLUMN metric_series_registry.series_key IS '指标序列的64字符小写十六进制SHA-256摘要；自然键，不是雪花ID';
COMMENT ON COLUMN metric_series_registry.canonical_labels IS '用于序列和点身份的规范标签文本；主机与探针使用十进制雪花身份，字段顺序与编码影响摘要';
COMMENT ON COLUMN metric_series_registry.host_id IS '所属主机的正BIGINT雪花身份；逻辑关联hosts(id)，由应用事务校验及清理，不建立物理外键';
COMMENT ON COLUMN metric_series_registry.agent_id IS '所属探针的正BIGINT雪花身份；逻辑关联agents(id)，由应用事务校验及清理，不建立物理外键';
COMMENT ON COLUMN metric_series_registry.metric IS '有限指标目录中的指标名称文本';
COMMENT ON COLUMN metric_series_registry.retain_until IS '序列身份必须保留到的绝对时刻，清理时需核对依赖点与回执';
COMMENT ON COLUMN metric_series_registry.created_at IS '记录创建的绝对时刻，带时区时间';

COMMENT ON TABLE metric_availability IS '每个指标序列的最新可用性快照；逻辑关联序列摘要，由应用事务更新及清理，不保存指标数值';
COMMENT ON COLUMN metric_availability.series_key IS '指标序列的64字符小写十六进制SHA-256摘要；自然键，不是雪花ID；逻辑关联metric_series_registry(series_key)，由应用事务校验及清理，不建立物理外键';
COMMENT ON COLUMN metric_availability.collected_at IS '探针采集时刻的Unix毫秒时间戳，非雪花实体ID';
COMMENT ON COLUMN metric_availability.received_at IS '服务端接收的绝对时刻，带时区时间';
COMMENT ON COLUMN metric_availability.availability IS '可用性；AVAILABLE可用或UNAVAILABLE不可用';
COMMENT ON COLUMN metric_availability.reason IS '不可用原因代码；仅在UNAVAILABLE时非空；允许为空';
COMMENT ON COLUMN metric_availability.quality IS '质量标记文本数组；保存采集或确认质量，不保存指标数值';
COMMENT ON COLUMN metric_availability.expires_at IS '最新可用性快照到期的绝对时刻';

COMMENT ON TABLE metric_point_keys IS '跨分区全局指标点身份账本；序列与采集毫秒唯一，内容摘要不可变，仅允许首次补齐空存储摘要';
COMMENT ON COLUMN metric_point_keys.point_key IS '逻辑指标点的64字符小写十六进制SHA-256摘要；自然键，不是雪花ID';
COMMENT ON COLUMN metric_point_keys.series_key IS '指标序列的64字符小写十六进制SHA-256摘要；自然键，不是雪花ID；逻辑关联metric_series_registry(series_key)，由应用事务校验及清理，不建立物理外键';
COMMENT ON COLUMN metric_point_keys.canonical_labels IS '用于序列和点身份的规范标签文本；主机与探针使用十进制雪花身份，字段顺序与编码影响摘要';
COMMENT ON COLUMN metric_point_keys.collected_at IS '探针采集时刻的Unix毫秒时间戳，非雪花实体ID';
COMMENT ON COLUMN metric_point_keys.content_hash IS '原始全精度点内容的SHA-256摘要；用于冲突检测，不含原始指标数值';
COMMENT ON COLUMN metric_point_keys.host_id IS '所属主机的正BIGINT雪花身份；逻辑关联hosts(id)，由应用事务校验及清理，不建立物理外键';
COMMENT ON COLUMN metric_point_keys.agent_id IS '所属探针的正BIGINT雪花身份；逻辑关联agents(id)，由应用事务校验及清理，不建立物理外键';
COMMENT ON COLUMN metric_point_keys.recovery_generation IS '恢复信任代际的高熵文本；需与当前受信任代际完全一致，不是雪花实体ID';
COMMENT ON COLUMN metric_point_keys.credential_version IS '探针凭据正版本计数器；用于撤销旧凭据和连接，非雪花实体ID';
COMMENT ON COLUMN metric_point_keys.first_received_at IS '服务端首次接收的绝对时刻；重传不得改变该时间锚点';
COMMENT ON COLUMN metric_point_keys.storage_hash IS '锁定VictoriaMetrics编码后的内容SHA-256摘要；允许从空值补齐一次，不保存数值，不能覆盖原content_hash';

COMMENT ON TABLE metric_receipts IS '按首次接收UTC日分区的无值指标回执；PENDING进入CONFIRMED或REJECTED后不可变，实际数值只在VictoriaMetrics';
COMMENT ON COLUMN metric_receipts.point_key IS '逻辑指标点的64字符小写十六进制SHA-256摘要；自然键，不是雪花ID；逻辑关联metric_point_keys(point_key,first_received_at)，由应用事务校验及清理，不建立物理外键';
COMMENT ON COLUMN metric_receipts.first_received_at IS '服务端首次接收的绝对时刻；重传不得改变该时间锚点；逻辑关联metric_point_keys(point_key,first_received_at)，由应用事务校验及清理，不建立物理外键';
COMMENT ON COLUMN metric_receipts.first_sample_age_ms IS '首次接收时样本年龄，单位毫秒，非负且不可被重传刷新';
COMMENT ON COLUMN metric_receipts.quality IS '质量标记文本数组；保存采集或确认质量，不保存指标数值';
COMMENT ON COLUMN metric_receipts.status IS '确认状态；PENDING待裁决、CONFIRMED已精确读回确认、REJECTED已拒绝；终态不可再改';
COMMENT ON COLUMN metric_receipts.reason IS '当前等待、确认或拒绝原因代码，初始为AWAITING_VM';
COMMENT ON COLUMN metric_receipts.storage_outcome IS '存储读回结果；UNKNOWN未知、MATCH匹配、ABSENT_AT_CHECK检查时不存在、CONFLICT冲突';
COMMENT ON COLUMN metric_receipts.retry_until IS '传输重试边界，严格等于首次接收后10分钟';
COMMENT ON COLUMN metric_receipts.hard_deadline IS '确认硬截止，严格等于首次接收后15分钟；达到截止不得新确认';
COMMENT ON COLUMN metric_receipts.protect_until IS '回执保护到期，严格等于首次接收后7天10分钟';
COMMENT ON COLUMN metric_receipts.first_confirmed_at IS '首次精确读回确认的绝对时刻；仅CONFIRMED状态非空；允许为空';
COMMENT ON COLUMN metric_receipts.terminal_at IS '进入终态的绝对时刻；PENDING时必须为空';
COMMENT ON COLUMN metric_receipts.row_version IS '回执行并发裁决版本计数器，不是雪花ID';
COMMENT ON COLUMN metric_receipts.reconciliation_attempts IS 'VictoriaMetrics读回核对的累计尝试次数';
COMMENT ON COLUMN metric_receipts.last_checked_at IS '最近一次执行存储读回核对的绝对时刻；允许为空';
COMMENT ON COLUMN metric_receipts.next_check_at IS '下一次允许执行待决核对的绝对时刻';

COMMENT ON TABLE metric_sample_associations IS '探针随机sampleId到全局逻辑点摘要的去重关联；换样本关联不能创建第二个逻辑点';
COMMENT ON COLUMN metric_sample_associations.agent_id IS '所属探针的正BIGINT雪花身份；逻辑关联agents(id)，由应用事务校验及清理，不建立物理外键';
COMMENT ON COLUMN metric_sample_associations.sample_id IS '探针生成的随机样本UUID，负责传输关联和去重；不是雪花实体ID';
COMMENT ON COLUMN metric_sample_associations.point_key IS '逻辑指标点的64字符小写十六进制SHA-256摘要；自然键，不是雪花ID；逻辑关联metric_point_keys(point_key)，由应用事务校验及清理，不建立物理外键';

COMMENT ON TABLE metric_terminal_audits IS '指标终结结果分钟聚合审计；按探针、分钟与原因结果聚合，不保存原始指标值，默认保留七天';
COMMENT ON COLUMN metric_terminal_audits.agent_id IS '所属探针的正BIGINT雪花身份；逻辑关联agents(id)，由应用事务校验及清理，不建立物理外键';
COMMENT ON COLUMN metric_terminal_audits.audit_minute IS '聚合审计所属分钟的绝对时刻，按分钟截断';
COMMENT ON COLUMN metric_terminal_audits.reason IS '指标终结原因代码，用于同分钟聚合';
COMMENT ON COLUMN metric_terminal_audits.status IS '聚合终态结果文本，来源于CONFIRMED或REJECTED回执';
COMMENT ON COLUMN metric_terminal_audits.storage_outcome IS '聚合存储裁决结果文本，对应UNKNOWN、MATCH、ABSENT_AT_CHECK或CONFLICT';
COMMENT ON COLUMN metric_terminal_audits.point_count IS '同一聚合维度中的逻辑指标点数量，必须为正数';
COMMENT ON COLUMN metric_terminal_audits.identity_digest IS '参与审计的身份材料SHA-256摘要；不保存原始秘密或指标值';
COMMENT ON COLUMN metric_terminal_audits.created_at IS '记录创建的绝对时刻，带时区时间';
COMMENT ON COLUMN metric_terminal_audits.expires_at IS '聚合审计清理时刻，默认创建后7天';

COMMENT ON TABLE metric_loss_generations IS '探针当前随机缓冲代际及丢弃序号；探针键为雪花引用，spool_generation为随机UUID';
COMMENT ON COLUMN metric_loss_generations.agent_id IS '所属探针的正BIGINT雪花身份；逻辑关联agents(id)，由应用事务校验及清理，不建立物理外键';
COMMENT ON COLUMN metric_loss_generations.spool_generation IS '探针本地缓冲的随机代际UUID；不得替换为雪花实体ID或与恢复代际混用';
COMMENT ON COLUMN metric_loss_generations.last_loss_seq IS '当前随机缓冲代际已接收的最大正丢弃序号，单调递增';
COMMENT ON COLUMN metric_loss_generations.first_received_at IS '服务端首次接收的绝对时刻；重传不得改变该时间锚点';

COMMENT ON TABLE metric_loss_generation_history IS '已退役的探针缓冲代际记录；阻止旧随机代际重放，组合主键去重';
COMMENT ON COLUMN metric_loss_generation_history.agent_id IS '所属探针的正BIGINT雪花身份；逻辑关联agents(id)，由应用事务校验及清理，不建立物理外键';
COMMENT ON COLUMN metric_loss_generation_history.spool_generation IS '探针本地缓冲的随机代际UUID；不得替换为雪花实体ID或与恢复代际混用';
COMMENT ON COLUMN metric_loss_generation_history.retired_at IS '随机缓冲代际退役的绝对时刻';

COMMENT ON TABLE metric_discard_summaries IS '探针缓冲丢弃摘要账本；探针、随机代际与loss_seq组成主键，默认保留24小时';
COMMENT ON COLUMN metric_discard_summaries.agent_id IS '所属探针的正BIGINT雪花身份；逻辑关联agents(id)，由应用事务校验及清理，不建立物理外键';
COMMENT ON COLUMN metric_discard_summaries.spool_generation IS '探针本地缓冲的随机代际UUID；不得替换为雪花实体ID或与恢复代际混用';
COMMENT ON COLUMN metric_discard_summaries.loss_seq IS '当前缓冲代际内严格递增的正丢弃序号；非雪花实体ID';
COMMENT ON COLUMN metric_discard_summaries.summary_hash IS '规范丢弃摘要的SHA-256摘要，用于相同代际序号的幂等和冲突检查';
COMMENT ON COLUMN metric_discard_summaries.point_count IS '摘要携带的样本明细数，允许0至200';
COMMENT ON COLUMN metric_discard_summaries.reason IS '缓冲丢弃原因代码，如容量淘汰或无法恢复';
COMMENT ON COLUMN metric_discard_summaries.incomplete IS '是否缺少部分丢弃明细；true时不可据此声称完整点集合';
COMMENT ON COLUMN metric_discard_summaries.missing_summary_count IS '已知缺失摘要数，范围0至9007199254740991';
COMMENT ON COLUMN metric_discard_summaries.first_received_at IS '服务端首次接收的绝对时刻；重传不得改变该时间锚点';
COMMENT ON COLUMN metric_discard_summaries.expires_at IS '丢弃摘要清理时刻，默认首次接收后24小时';

COMMENT ON TABLE metric_discard_points IS '丢弃摘要中的有限样本明细；逻辑关联三列摘要键，父摘要清理由应用事务显式删除本表依赖';
COMMENT ON COLUMN metric_discard_points.agent_id IS '所属探针的正BIGINT雪花身份；逻辑关联metric_discard_summaries(agent_id,spool_generation,loss_seq)，由应用事务校验及清理，不建立物理外键';
COMMENT ON COLUMN metric_discard_points.spool_generation IS '探针本地缓冲的随机代际UUID；不得替换为雪花实体ID或与恢复代际混用；逻辑关联metric_discard_summaries(agent_id,spool_generation,loss_seq)，由应用事务校验及清理，不建立物理外键';
COMMENT ON COLUMN metric_discard_points.loss_seq IS '当前缓冲代际内严格递增的正丢弃序号；非雪花实体ID；逻辑关联metric_discard_summaries(agent_id,spool_generation,loss_seq)，由应用事务校验及清理，不建立物理外键';
COMMENT ON COLUMN metric_discard_points.sample_id IS '探针生成的随机样本UUID，负责传输关联和去重；不是雪花实体ID';
COMMENT ON COLUMN metric_discard_points.point_key_hash IS '可选逻辑指标点摘要，关联metric_point_keys.point_key；允许为空，不能凭摘要证明实际存储成功';

COMMENT ON TABLE metric_input_audits IS '指标入口拒绝或异常分钟聚合审计；按探针与分钟去重，保存计数和身份摘要，默认保留七天';
COMMENT ON COLUMN metric_input_audits.agent_id IS '所属探针的正BIGINT雪花身份；逻辑关联agents(id)，由应用事务校验及清理，不建立物理外键';
COMMENT ON COLUMN metric_input_audits.audit_minute IS '聚合审计所属分钟的绝对时刻，按分钟截断';
COMMENT ON COLUMN metric_input_audits.observation_count IS '该分钟被归入入口审计的观测数量，必须为正数';
COMMENT ON COLUMN metric_input_audits.reason IS '入口拒绝或异常的有限原因代码';
COMMENT ON COLUMN metric_input_audits.identity_digest IS '参与审计的身份材料SHA-256摘要；不保存原始秘密或指标值';
COMMENT ON COLUMN metric_input_audits.expires_at IS '入口审计清理时刻，默认产生后7天';

COMMENT ON TABLE alert_rules IS '主机探针阈值告警规则；雪花主键、有限维度和阈值，软删除保留规则修订与告警引用';
COMMENT ON COLUMN alert_rules.id IS '正BIGINT雪花实体主键；由官方CosId显式供号，对外传输规范正十进制字符串';
COMMENT ON COLUMN alert_rules.host_id IS '所属主机的正BIGINT雪花身份；逻辑关联hosts(id)，由应用事务校验及清理，不建立物理外键';
COMMENT ON COLUMN alert_rules.agent_id IS '所属探针的正BIGINT雪花身份；逻辑关联agents(id)，由应用事务校验及清理，不建立物理外键';
COMMENT ON COLUMN alert_rules.name IS '业务显示名称文本';
COMMENT ON COLUMN alert_rules.metric IS '有限指标目录中的指标名称文本';
COMMENT ON COLUMN alert_rules.dimensions IS '有限维度选择的JSON对象，键和值必须符合指标目录';
COMMENT ON COLUMN alert_rules.trigger_operator IS '触发比较运算；GT大于、GTE大于等于、LT小于、LTE小于等于';
COMMENT ON COLUMN alert_rules.trigger_threshold IS '触发阈值，单位随metric定义；必须为有限双精度数，拒绝NaN和正负无穷';
COMMENT ON COLUMN alert_rules.recovery_operator IS '恢复比较运算；GT大于、GTE大于等于、LT小于、LTE小于等于';
COMMENT ON COLUMN alert_rules.recovery_threshold IS '恢复阈值，单位随metric定义；必须为有限双精度数，拒绝NaN和正负无穷';
COMMENT ON COLUMN alert_rules.severity IS '告警严重级别；业务值为WARNING警告或CRITICAL严重';
COMMENT ON COLUMN alert_rules.enabled IS '是否参与新告警评估；停用不抹除历史事件';
COMMENT ON COLUMN alert_rules.version IS '乐观锁或配置版本计数器，用于并发更新检测，不是实体ID';
COMMENT ON COLUMN alert_rules.created_at IS '记录创建的绝对时刻，带时区时间';
COMMENT ON COLUMN alert_rules.updated_at IS '最近一次业务更新的绝对时刻，带时区时间';
COMMENT ON COLUMN alert_rules.deleted_at IS '软删除或清理完成的绝对时刻；为空表示尚未删除';

COMMENT ON TABLE alert_rule_revisions IS '告警规则版本快照；规则雪花键与版本唯一，JSON内实体身份使用规范十进制字符串';
COMMENT ON COLUMN alert_rule_revisions.rule_id IS '关联告警规则的正BIGINT雪花身份；逻辑关联alert_rules(id)，由应用事务校验及清理，不建立物理外键';
COMMENT ON COLUMN alert_rule_revisions.version IS '乐观锁或配置版本计数器，用于并发更新检测，不是实体ID';
COMMENT ON COLUMN alert_rule_revisions.configuration IS '该规则版本的不可变JSON配置快照；实体身份以规范十进制字符串保存';
COMMENT ON COLUMN alert_rule_revisions.recorded_at IS '规则修订快照记录的绝对时刻';

COMMENT ON TABLE alert_evaluation_state IS '单规则告警评估状态；按规则雪花键定位，毫秒水位单调推进，活动告警为应用维护的逻辑关联';
COMMENT ON COLUMN alert_evaluation_state.rule_id IS '关联告警规则的正BIGINT雪花身份；逻辑关联alert_rules(id)，由应用事务校验及清理，不建立物理外键';
COMMENT ON COLUMN alert_evaluation_state.rule_version IS '当前评估所使用的规则版本计数器';
COMMENT ON COLUMN alert_evaluation_state.watermark IS '已处理采集时刻的单调水位，单位Unix毫秒；0表示尚无水位';
COMMENT ON COLUMN alert_evaluation_state.latest_eligible IS '最近合格采集点时刻，单位Unix毫秒；0表示尚无合格点';
COMMENT ON COLUMN alert_evaluation_state.trigger_start IS '当前连续触发窗口起点，单位Unix毫秒；0表示无有效窗口';
COMMENT ON COLUMN alert_evaluation_state.trigger_count IS '当前连续触发窗口的合格点数量';
COMMENT ON COLUMN alert_evaluation_state.recovery_start IS '当前连续恢复窗口起点，单位Unix毫秒；0表示无有效窗口';
COMMENT ON COLUMN alert_evaluation_state.recovery_count IS '当前连续恢复窗口的合格点数量';
COMMENT ON COLUMN alert_evaluation_state.active_alert_id IS '当前阈值活动告警雪花身份；逻辑关联alerts.id，应用事务维护，无物理外键；允许为空';
COMMENT ON COLUMN alert_evaluation_state.no_data_alert_id IS '当前无数据活动告警雪花身份；逻辑关联alerts.id，应用事务维护，无物理外键；允许为空';
COMMENT ON COLUMN alert_evaluation_state.created_at IS '记录创建的绝对时刻，带时区时间';

COMMENT ON TABLE alerts IS '阈值或无数据告警实体；未恢复指纹唯一，FIRING或ACKNOWLEDGED最终进入RESOLVED';
COMMENT ON COLUMN alerts.id IS '正BIGINT雪花实体主键；由官方CosId显式供号，对外传输规范正十进制字符串';
COMMENT ON COLUMN alerts.rule_id IS '关联告警规则的正BIGINT雪花身份；逻辑关联alert_rules(id)，由应用事务校验及清理，不建立物理外键';
COMMENT ON COLUMN alerts.rule_version IS '触发该告警的规则版本快照计数器';
COMMENT ON COLUMN alerts.host_id IS '所属主机的正BIGINT雪花身份；逻辑关联hosts(id)，由应用事务校验及清理，不建立物理外键';
COMMENT ON COLUMN alerts.agent_id IS '所属探针的正BIGINT雪花身份；逻辑关联agents(id)，由应用事务校验及清理，不建立物理外键';
COMMENT ON COLUMN alerts.fingerprint IS '规则、资源、维度及告警种类的SHA-256指纹；未恢复告警保持指纹唯一';
COMMENT ON COLUMN alerts.kind IS '告警种类；THRESHOLD阈值或NO_DATA无数据';
COMMENT ON COLUMN alerts.status IS '告警状态；FIRING触发中、ACKNOWLEDGED已确认或RESOLVED已恢复';
COMMENT ON COLUMN alerts.severity IS '告警严重级别；业务值为WARNING警告或CRITICAL严重';
COMMENT ON COLUMN alerts.started_at IS '本次告警开始的绝对时刻';
COMMENT ON COLUMN alerts.resolved_at IS '告警恢复的绝对时刻；尚未恢复时为空';
COMMENT ON COLUMN alerts.acknowledged_at IS '用户确认告警的绝对时刻；允许为空';
COMMENT ON COLUMN alerts.acknowledged_by IS '确认告警的用户雪花身份；逻辑关联iam_users(id)，由应用事务校验及清理，不建立物理外键；允许为空';
COMMENT ON COLUMN alerts.reason IS '本次告警触发或恢复原因代码';

COMMENT ON TABLE alert_events IS '告警触发与恢复事实事件；正BIGINT雪花主键，关联告警与主机，供可靠发布和通知去重';
COMMENT ON COLUMN alert_events.id IS '正BIGINT雪花实体主键；由官方CosId显式供号，对外传输规范正十进制字符串';
COMMENT ON COLUMN alert_events.alert_id IS '关联告警实体的正BIGINT雪花身份；逻辑关联alerts(id)，由应用事务校验及清理，不建立物理外键';
COMMENT ON COLUMN alert_events.host_id IS '所属主机的正BIGINT雪花身份；逻辑关联hosts(id)，由应用事务校验及清理，不建立物理外键';
COMMENT ON COLUMN alert_events.event_type IS '告警事件类型；业务值为TRIGGERED触发或RECOVERED恢复';
COMMENT ON COLUMN alert_events.occurred_at IS '业务事实发生的绝对时刻，带时区时间';

COMMENT ON TABLE alert_outbox IS '告警消息可靠发布箱；沿用告警事件雪花键，保存冻结正文、重试预算与当前发布尝试逻辑关联';
COMMENT ON COLUMN alert_outbox.event_id IS '关联告警事件的正BIGINT雪花身份；逻辑关联alert_events(id)，由应用事务校验及清理，不建立物理外键';
COMMENT ON COLUMN alert_outbox.payload IS '待发布冻结消息正文，实体ID使用规范十进制字符串；重试不得改写正文';
COMMENT ON COLUMN alert_outbox.created_at IS '记录创建的绝对时刻，带时区时间';
COMMENT ON COLUMN alert_outbox.published_at IS '成功发布后的绝对时刻；为空表示尚未发布完成';
COMMENT ON COLUMN alert_outbox.attempt_no IS '从首次发布开始累计的尝试序号；普通计数器，不是雪花ID';
COMMENT ON COLUMN alert_outbox.retry_cycle_start IS '本轮自动重试开始时的累计尝试基数；每轮按差值限制8次';
COMMENT ON COLUMN alert_outbox.current_attempt IS '当前发布尝试雪花身份；逻辑关联alert_publish_attempts.id，由应用事务维护，无物理外键；允许为空';
COMMENT ON COLUMN alert_outbox.lease_until IS '当前发布处理租约到期的绝对时刻；允许为空';
COMMENT ON COLUMN alert_outbox.next_attempt_at IS '下一次允许执行重试的绝对时刻';
COMMENT ON COLUMN alert_outbox.last_reason IS '最近发布失败或等待原因代码；允许为空';
COMMENT ON COLUMN alert_outbox.manual_review IS '是否停止自动重试并要求人工复核；true表示已进入人工处理';

COMMENT ON TABLE alert_publish_attempts IS '单次AMQP发布裁决账本；雪花尝试主键，随机通道代际与通道序号标识confirm/return所属发送';
COMMENT ON COLUMN alert_publish_attempts.id IS '正BIGINT雪花实体主键；由官方CosId显式供号，对外传输规范正十进制字符串';
COMMENT ON COLUMN alert_publish_attempts.event_id IS '关联告警事件的正BIGINT雪花身份；逻辑关联alert_outbox(event_id)，由应用事务校验及清理，不建立物理外键';
COMMENT ON COLUMN alert_publish_attempts.attempt_no IS '从首次发布开始累计的尝试序号；普通计数器，不是雪花ID';
COMMENT ON COLUMN alert_publish_attempts.channel_generation IS 'AMQP通道生命周期的随机UUID；不是雪花实体ID';
COMMENT ON COLUMN alert_publish_attempts.publish_sequence IS '该通道内的AMQP发布序号计数器，必须与channel_generation共同判定confirm和return';
COMMENT ON COLUMN alert_publish_attempts.routing_key IS '本次发送实际采用的AMQP路由键文本';
COMMENT ON COLUMN alert_publish_attempts.body_hash IS '冻结消息正文的SHA-256摘要，重发与回执必须核对';
COMMENT ON COLUMN alert_publish_attempts.started_at IS '本次发布尝试开始的绝对时刻';
COMMENT ON COLUMN alert_publish_attempts.deadline IS '本次confirm或return裁决截止的绝对时刻';
COMMENT ON COLUMN alert_publish_attempts.completed_at IS '本次尝试终结的绝对时刻；为空表示仍待裁决';
COMMENT ON COLUMN alert_publish_attempts.returned IS '是否收到无法路由的basic.return';
COMMENT ON COLUMN alert_publish_attempts.confirmed IS '发布确认结果；true为ack、false为nack、空值表示尚未收到确认';
COMMENT ON COLUMN alert_publish_attempts.reason IS '本次发布完成、失败或超时原因代码；允许为空';

COMMENT ON TABLE alert_consumer_inbox IS '告警消费者幂等收件箱；消费者名称与事件雪花键组成主键，防止重复通知';
COMMENT ON COLUMN alert_consumer_inbox.consumer_name IS '消费者固定名称，与事件雪花身份共同组成幂等键';
COMMENT ON COLUMN alert_consumer_inbox.event_id IS '关联告警事件的正BIGINT雪花身份；逻辑关联alert_events(id)，由应用事务校验及清理，不建立物理外键';
COMMENT ON COLUMN alert_consumer_inbox.received_at IS '服务端接收的绝对时刻，带时区时间';

COMMENT ON TABLE alert_notifications IS '用户告警通知实体；雪花主键，按事件用户唯一；用户、主机和告警引用由服务事务校验';
COMMENT ON COLUMN alert_notifications.id IS '正BIGINT雪花实体主键；由官方CosId显式供号，对外传输规范正十进制字符串';
COMMENT ON COLUMN alert_notifications.event_id IS '关联告警事件的正BIGINT雪花身份；逻辑关联alert_events(id)，由应用事务校验及清理，不建立物理外键';
COMMENT ON COLUMN alert_notifications.user_id IS '关联用户的正BIGINT雪花身份；逻辑关联iam_users(id)，由应用事务校验及清理，不建立物理外键';
COMMENT ON COLUMN alert_notifications.host_id IS '所属主机的正BIGINT雪花身份；逻辑关联hosts(id)，由应用事务校验及清理，不建立物理外键';
COMMENT ON COLUMN alert_notifications.alert_id IS '关联告警实体的正BIGINT雪花身份；逻辑关联alerts(id)，由应用事务校验及清理，不建立物理外键';
COMMENT ON COLUMN alert_notifications.event_type IS '告警事件类型；业务值为TRIGGERED触发或RECOVERED恢复';
COMMENT ON COLUMN alert_notifications.occurred_at IS '业务事实发生的绝对时刻，带时区时间';

COMMENT ON TABLE alert_consume_failures IS '告警消费失败重试状态；沿用事件雪花键，保存重试次数、下次执行时刻及人工复核标记';
COMMENT ON COLUMN alert_consume_failures.event_id IS '失败消费的告警事件雪花身份；逻辑关联alert_events.id，由应用事务校验，无物理外键';
COMMENT ON COLUMN alert_consume_failures.attempts IS '该事件消费重试的累计次数计数器';
COMMENT ON COLUMN alert_consume_failures.next_attempt_at IS '下一次允许执行重试的绝对时刻；允许为空';
COMMENT ON COLUMN alert_consume_failures.reason IS '最近消费失败或无法通知的原因代码';
COMMENT ON COLUMN alert_consume_failures.manual_review IS '是否停止自动重试并要求人工复核；true表示已进入人工处理';
COMMENT ON COLUMN alert_consume_failures.created_at IS '记录创建的绝对时刻，带时区时间';
COMMENT ON COLUMN alert_consume_failures.updated_at IS '最近一次业务更新的绝对时刻，带时区时间';

COMMENT ON TABLE host_operation_changes IS '主机操作安全变更摘要；雪花主键，仅保留允许字段与关联标识，不保存秘密或完整请求正文';
COMMENT ON COLUMN host_operation_changes.id IS '正BIGINT雪花实体主键；由官方CosId显式供号，对外传输规范正十进制字符串';
COMMENT ON COLUMN host_operation_changes.host_id IS '所属主机的正BIGINT雪花身份；逻辑关联hosts(id)，由应用事务校验及清理，不建立物理外键';
COMMENT ON COLUMN host_operation_changes.actor_id IS '执行主机变更的用户雪花身份；逻辑关联iam_users(id)，由应用事务校验及清理，不建立物理外键';
COMMENT ON COLUMN host_operation_changes.action IS '主机操作动作代码，标识创建、修改、绑定或授权等业务操作';
COMMENT ON COLUMN host_operation_changes.outcome IS '操作结果；SUCCESS成功、FAILURE失败或DENIED拒绝';
COMMENT ON COLUMN host_operation_changes.correlation_id IS '用于关联本次操作与请求的文本标识，不是雪花实体主键';
COMMENT ON COLUMN host_operation_changes.safe_fields IS '只包含允许字段的JSON变更摘要；实体ID采用规范十进制字符串，禁止凭据和敏感正文';
COMMENT ON COLUMN host_operation_changes.occurred_at IS '业务事实发生的绝对时刻，带时区时间';
COMMENT ON COLUMN host_operation_changes.received_at IS '服务端接收的绝对时刻，带时区时间';

COMMENT ON TABLE diagnostic_evidence IS '只读诊断证据归档元数据；雪花主键与随机请求UUID分离，对象字节独立存储，固定接收后七天到期';
COMMENT ON COLUMN diagnostic_evidence.id IS '正BIGINT雪花实体主键；由官方CosId显式供号，对外传输规范正十进制字符串';
COMMENT ON COLUMN diagnostic_evidence.host_id IS '所属主机的正BIGINT雪花身份；逻辑关联hosts(id)，由应用事务校验及清理，不建立物理外键';
COMMENT ON COLUMN diagnostic_evidence.agent_id IS '所属探针的正BIGINT雪花身份；逻辑关联agents(id)，由应用事务校验及清理，不建立物理外键；允许为空';
COMMENT ON COLUMN diagnostic_evidence.connection_epoch IS '采集证据所绑定的连接代次计数器，非负且不是雪花ID';
COMMENT ON COLUMN diagnostic_evidence.correlation_id IS '证据采集请求的随机UUID，唯一；逻辑对应evidence_request_history.correlation_id，不是雪花实体主键';
COMMENT ON COLUMN diagnostic_evidence.evidence_type IS '只读证据类别代码，由有限采集能力和参数合同约束';
COMMENT ON COLUMN diagnostic_evidence.source IS '证据采集来源文本，如允许的日志源或系统状态源';
COMMENT ON COLUMN diagnostic_evidence.collected_at IS '探针采集证据的绝对时刻，带时区时间';
COMMENT ON COLUMN diagnostic_evidence.received_at IS '服务端接收的绝对时刻，带时区时间';
COMMENT ON COLUMN diagnostic_evidence.expires_at IS '归档到期绝对时刻，严格等于received_at后604800秒，即7天';
COMMENT ON COLUMN diagnostic_evidence.owner_id IS '发起证据请求并拥有该次归档的用户雪花身份；逻辑关联iam_users(id)，由应用事务校验及清理，不建立物理外键';
COMMENT ON COLUMN diagnostic_evidence.authorization_scope IS '冻结授权范围JSON，包含规范十进制用户主机角色身份及代际和权限版本';
COMMENT ON COLUMN diagnostic_evidence.policy_version IS '证据授权和采集策略版本文本';
COMMENT ON COLUMN diagnostic_evidence.object_key IS '对象存储中唯一证据地址文本；通过已保存键访问，不是数据库外键';
COMMENT ON COLUMN diagnostic_evidence.object_size IS '归档对象实际字节数，范围1至262144字节';
COMMENT ON COLUMN diagnostic_evidence.sha256 IS '归档对象字节的SHA-256摘要，用于读回完整性核验';
COMMENT ON COLUMN diagnostic_evidence.window_start IS '请求或实际证据时间窗口起始绝对时刻；允许为空';
COMMENT ON COLUMN diagnostic_evidence.window_end IS '请求或实际证据时间窗口结束绝对时刻；允许为空';
COMMENT ON COLUMN diagnostic_evidence.truncated IS '证据是否因预算被截断；true不能解读为完整结果';
COMMENT ON COLUMN diagnostic_evidence.quality IS '质量标记文本数组；保存采集或确认质量，不保存指标数值';
COMMENT ON COLUMN diagnostic_evidence.status IS '归档状态；RESERVED已预留、READY可读、DELETING清理中或DELETED已删除';
COMMENT ON COLUMN diagnostic_evidence.cleanup_attempts IS '对象清理累计尝试次数计数器';
COMMENT ON COLUMN diagnostic_evidence.next_cleanup_at IS '下一次允许尝试到期对象清理的绝对时刻';
COMMENT ON COLUMN diagnostic_evidence.cleanup_reason IS '最近清理失败或等待原因代码；允许为空';
COMMENT ON COLUMN diagnostic_evidence.deleted_at IS '软删除或清理完成的绝对时刻；为空表示尚未删除';

COMMENT ON TABLE evidence_quota_locks IS '证据请求用户或主机配额锁；自然user:/host:十进制键，随机在途关联UUID与租约防止并发越额';
COMMENT ON COLUMN evidence_quota_locks.quota_key IS '配额自然主键，形式为user:用户雪花ID或host:主机雪花ID；实体段使用规范十进制文本';
COMMENT ON COLUMN evidence_quota_locks.inflight_id IS '在途证据请求的随机UUID；逻辑对应evidence_request_history.correlation_id，非雪花ID；允许为空';
COMMENT ON COLUMN evidence_quota_locks.inflight_until IS '在途证据配额占用租约的绝对截止时刻；允许为空';

COMMENT ON TABLE evidence_request_history IS '证据请求限流历史；雪花实体主键，原随机请求关联UUID独立唯一；用户主机为逻辑关联';
COMMENT ON COLUMN evidence_request_history.correlation_id IS '证据请求随机关联UUID，唯一；与诊断证据及在途配额关联，不是新增雪花实体主键';
COMMENT ON COLUMN evidence_request_history.user_id IS '关联用户的正BIGINT雪花身份；逻辑关联iam_users(id)，由应用事务校验及清理，不建立物理外键';
COMMENT ON COLUMN evidence_request_history.host_id IS '所属主机的正BIGINT雪花身份；逻辑关联hosts(id)，由应用事务校验及清理，不建立物理外键';
COMMENT ON COLUMN evidence_request_history.requested_at IS '服务端接受证据请求的绝对时刻，用于用户与主机限流窗口';
COMMENT ON COLUMN evidence_request_history.id IS '正BIGINT雪花实体主键；由官方CosId显式供号，对外传输规范正十进制字符串';

COMMENT ON TABLE cosid_machine IS 'CosId 4.1.1官方JDBC节点租约表；由官方组件申请、续租、释放和防时钟回退；字段保持官方类型，不是业务雪花实体表';
COMMENT ON COLUMN cosid_machine.name IS 'CosId官方机器记录唯一名称，组合命名空间与机器号；不是业务雪花实体ID';
COMMENT ON COLUMN cosid_machine.namespace IS 'CosId节点分配命名空间；隔离不同环境或发号器的节点租约';
COMMENT ON COLUMN cosid_machine.machine_id IS 'CosId官方机器号整数；本项目运行分配范围0至511，安装种子保留节点1023';
COMMENT ON COLUMN cosid_machine.last_timestamp IS 'CosId官方兼容时间戳；租约存储将其作为单调版本和时间水位的联合保护值，不是业务实体ID';
COMMENT ON COLUMN cosid_machine.instance_id IS '当前持有节点租约的实例身份文本；空字符串用于已释放或未持有状态';
COMMENT ON COLUMN cosid_machine.distribute_time IS 'CosId官方最近分配时间，单位Unix毫秒；0表示尚未分配';
COMMENT ON COLUMN cosid_machine.revert_time IS 'CosId官方最近回收时间，单位Unix毫秒；0表示尚未回收';
COMMENT ON COLUMN cosid_machine.stable IS 'CosId官方稳定节点标记，smallint存储布尔语义，0为否、1为是';
COMMENT ON COLUMN cosid_machine.renew_time IS 'CosId官方最近成功续租的服务端时刻，单位Unix毫秒；0为初始值';
COMMENT ON COLUMN cosid_machine.watermark IS 'CosId官方不回退的发号时间水位，单位Unix毫秒，用于新持有者等待时钟安全边界';
COMMENT ON COLUMN cosid_machine.lease_version IS 'CosId官方租约版本令牌，CAS续租及释放时核验；不是雪花实体主键';

-- 只为正常新建或复用的指标分区复制父备注；CREATE OR REPLACE保留原owner与执行ACL。
CREATE OR REPLACE FUNCTION ensure_metric_receipt_partition(received_day date) RETURNS void
LANGUAGE plpgsql SECURITY DEFINER
SET search_path FROM CURRENT SET TimeZone TO 'UTC' SET DateStyle TO 'ISO, YMD' AS $$
DECLARE
    parent_id oid := 'metric_receipts'::regclass;
    partition_schema name;
    partition_name text;
    expected_bound text;
    actual_bound text;
    database_day date := (clock_timestamp() AT TIME ZONE 'UTC')::date;
BEGIN
    -- 边界仅允许今天及刚跨午夜的昨天；拒绝 NULL、未来或任意历史建表请求。
    IF received_day IS NULL OR received_day NOT BETWEEN database_day-1 AND database_day THEN
        RAISE EXCEPTION 'Metric partition date is outside the receiving window' USING ERRCODE='22023';
    END IF;
    SELECT namespace.nspname INTO STRICT partition_schema
      FROM pg_catalog.pg_class parent JOIN pg_catalog.pg_namespace namespace ON namespace.oid=parent.relnamespace
      WHERE parent.oid=parent_id;
    partition_name := 'metric_receipts_' || to_char(received_day,'YYYYMMDD');
    expected_bound := format('FOR VALUES FROM (%L) TO (%L)',
        (received_day::timestamp AT TIME ZONE 'UTC')::text,((received_day+1)::timestamp AT TIME ZONE 'UTC')::text);
    SELECT pg_catalog.pg_get_expr(child.relpartbound,child.oid) INTO actual_bound
      FROM pg_catalog.pg_inherits inheritance JOIN pg_catalog.pg_class child ON child.oid=inheritance.inhrelid
      JOIN pg_catalog.pg_namespace namespace ON namespace.oid=child.relnamespace
      WHERE inheritance.inhparent=parent_id AND namespace.nspname=partition_schema AND child.relname=partition_name;
    IF actual_bound=expected_bound THEN
        -- 分区备注沿用父表中文说明；只更新元数据，不改变分区边界、锁或接收窗口。
        DECLARE inherited_column record;
        BEGIN
            IF pg_catalog.obj_description(to_regclass(format('%I.%I',partition_schema,partition_name)),'pg_class')
                IS DISTINCT FROM '指标回执UTC日分区；'||pg_catalog.obj_description(parent_id,'pg_class') THEN
                EXECUTE format('COMMENT ON TABLE %I.%I IS %L',partition_schema,partition_name,
                    '指标回执UTC日分区；'||pg_catalog.obj_description(parent_id,'pg_class'));
            END IF;
            FOR inherited_column IN
                SELECT attribute.attname,pg_catalog.col_description(parent_id,attribute.attnum) AS description
                FROM pg_catalog.pg_attribute attribute
                JOIN pg_catalog.pg_attribute child_attribute
                    ON child_attribute.attrelid=to_regclass(format('%I.%I',partition_schema,partition_name))
                    AND child_attribute.attname=attribute.attname AND NOT child_attribute.attisdropped
                WHERE attribute.attrelid=parent_id AND attribute.attnum>0 AND NOT attribute.attisdropped
                    AND pg_catalog.col_description(child_attribute.attrelid,child_attribute.attnum)
                        IS DISTINCT FROM pg_catalog.col_description(parent_id,attribute.attnum)
            LOOP
                EXECUTE format('COMMENT ON COLUMN %I.%I.%I IS %L',partition_schema,partition_name,
                    inherited_column.attname,inherited_column.description);
            END LOOP;
        END;
        RETURN;
    END IF;
    -- 只有缺失分区才拿 DDL 锁；正常逐点接收不阻塞父表读写。
    EXECUTE format('LOCK TABLE %I.metric_receipts IN ACCESS EXCLUSIVE MODE',partition_schema);
    SELECT pg_catalog.pg_get_expr(child.relpartbound,child.oid) INTO actual_bound
      FROM pg_catalog.pg_inherits inheritance JOIN pg_catalog.pg_class child ON child.oid=inheritance.inhrelid
      JOIN pg_catalog.pg_namespace namespace ON namespace.oid=child.relnamespace
      WHERE inheritance.inhparent=parent_id AND namespace.nspname=partition_schema AND child.relname=partition_name;
    IF actual_bound=expected_bound THEN
        -- 分区备注沿用父表中文说明；只更新元数据，不改变分区边界、锁或接收窗口。
        DECLARE inherited_column record;
        BEGIN
            IF pg_catalog.obj_description(to_regclass(format('%I.%I',partition_schema,partition_name)),'pg_class')
                IS DISTINCT FROM '指标回执UTC日分区；'||pg_catalog.obj_description(parent_id,'pg_class') THEN
                EXECUTE format('COMMENT ON TABLE %I.%I IS %L',partition_schema,partition_name,
                    '指标回执UTC日分区；'||pg_catalog.obj_description(parent_id,'pg_class'));
            END IF;
            FOR inherited_column IN
                SELECT attribute.attname,pg_catalog.col_description(parent_id,attribute.attnum) AS description
                FROM pg_catalog.pg_attribute attribute
                JOIN pg_catalog.pg_attribute child_attribute
                    ON child_attribute.attrelid=to_regclass(format('%I.%I',partition_schema,partition_name))
                    AND child_attribute.attname=attribute.attname AND NOT child_attribute.attisdropped
                WHERE attribute.attrelid=parent_id AND attribute.attnum>0 AND NOT attribute.attisdropped
                    AND pg_catalog.col_description(child_attribute.attrelid,child_attribute.attnum)
                        IS DISTINCT FROM pg_catalog.col_description(parent_id,attribute.attnum)
            LOOP
                EXECUTE format('COMMENT ON COLUMN %I.%I.%I IS %L',partition_schema,partition_name,
                    inherited_column.attname,inherited_column.description);
            END LOOP;
        END;
        RETURN;
    END IF;
    IF actual_bound IS NOT NULL THEN
        RAISE EXCEPTION 'Metric partition bounds do not match its receiving date' USING ERRCODE='23514';
    END IF;
    -- 不使用 IF NOT EXISTS，避免同名普通表被误认为有效分区。
    EXECUTE format('CREATE TABLE %I.%I PARTITION OF %I.metric_receipts FOR VALUES FROM (%L) TO (%L)',
        partition_schema,partition_name,partition_schema,
        (received_day::timestamp AT TIME ZONE 'UTC')::text,((received_day+1)::timestamp AT TIME ZONE 'UTC')::text);
        -- 分区备注沿用父表中文说明；只更新元数据，不改变分区边界、锁或接收窗口。
        DECLARE inherited_column record;
        BEGIN
            IF pg_catalog.obj_description(to_regclass(format('%I.%I',partition_schema,partition_name)),'pg_class')
                IS DISTINCT FROM '指标回执UTC日分区；'||pg_catalog.obj_description(parent_id,'pg_class') THEN
                EXECUTE format('COMMENT ON TABLE %I.%I IS %L',partition_schema,partition_name,
                    '指标回执UTC日分区；'||pg_catalog.obj_description(parent_id,'pg_class'));
            END IF;
            FOR inherited_column IN
                SELECT attribute.attname,pg_catalog.col_description(parent_id,attribute.attnum) AS description
                FROM pg_catalog.pg_attribute attribute
                JOIN pg_catalog.pg_attribute child_attribute
                    ON child_attribute.attrelid=to_regclass(format('%I.%I',partition_schema,partition_name))
                    AND child_attribute.attname=attribute.attname AND NOT child_attribute.attisdropped
                WHERE attribute.attrelid=parent_id AND attribute.attnum>0 AND NOT attribute.attisdropped
                    AND pg_catalog.col_description(child_attribute.attrelid,child_attribute.attnum)
                        IS DISTINCT FROM pg_catalog.col_description(parent_id,attribute.attnum)
            LOOP
                EXECUTE format('COMMENT ON COLUMN %I.%I.%I IS %L',partition_schema,partition_name,
                    inherited_column.attname,inherited_column.description);
            END LOOP;
        END;

END $$;

-- 与原V7一致固定可信schema和pg_temp顺序，避免调用者替换父表或函数。
DO $$ BEGIN
    EXECUTE format('ALTER FUNCTION %I.ensure_metric_receipt_partition(date) SET search_path TO pg_catalog, %I, pg_temp',current_schema(),current_schema());
END $$;

COMMENT ON FUNCTION ensure_metric_receipt_partition(date) IS '仅确保数据库当前UTC日或刚跨午夜前一日的指标接收分区；保留原锁与边界校验，同步父表及列中文备注，不授予运行角色通用DDL';
COMMENT ON FUNCTION drop_expired_metric_receipt_partitions() IS '每轮至多删除两个八天以前的合法空指标分区；锁后复核日期、边界、所属owner和空状态，返回实际删除数量';
COMMENT ON FUNCTION protect_audit_events() IS '审计不可变触发器函数；阻止应用身份更新、删除或清空审计，保留表owner维护能力';
COMMENT ON FUNCTION protect_registration_transition() IS '注册凭据状态机触发器函数；终态不可回退，凭据身份、秘密摘要、代际及签发期限元数据不可更改';
COMMENT ON FUNCTION protect_metric_receipt() IS '指标回执状态机触发器函数；身份与时间边界不可变，终态不可变，达到硬截止后不得确认';
COMMENT ON FUNCTION protect_metric_point_key() IS '逻辑点身份不可变触发器函数；仅允许原存储摘要为空时一次性补齐，其他列必须完全不变';

-- 为所有当前分区及索引同步中文备注；只写COMMENT，不新增关系、约束或索引。
DO $$
DECLARE relation record; attribute record; index_record record; history_column record; index_purpose text;
BEGIN
    FOR relation IN
        SELECT child.oid,namespace.nspname,child.relname FROM pg_catalog.pg_inherits inheritance
        JOIN pg_catalog.pg_class child ON child.oid=inheritance.inhrelid
        JOIN pg_catalog.pg_namespace namespace ON namespace.oid=child.relnamespace
        WHERE inheritance.inhparent='metric_receipts'::regclass AND namespace.nspname=current_schema()
    LOOP
        EXECUTE format('COMMENT ON TABLE %I.%I IS %L',relation.nspname,relation.relname,'指标回执UTC日分区；'||pg_catalog.obj_description('metric_receipts'::regclass,'pg_class'));
        FOR attribute IN
            SELECT parent_attribute.attname,pg_catalog.col_description('metric_receipts'::regclass,parent_attribute.attnum) AS description
            FROM pg_catalog.pg_attribute parent_attribute
            WHERE parent_attribute.attrelid='metric_receipts'::regclass AND parent_attribute.attnum>0 AND NOT parent_attribute.attisdropped
        LOOP
            EXECUTE format('COMMENT ON COLUMN %I.%I.%I IS %L',relation.nspname,relation.relname,attribute.attname,attribute.description);
        END LOOP;
    END LOOP;
    FOR index_record IN
        SELECT registered_index.indisprimary,registered_index.indisunique,index_relation.relname AS index_name,
            table_relation.relname AS table_name,namespace.nspname,
            pg_catalog.pg_get_indexdef(registered_index.indexrelid) AS definition
        FROM pg_catalog.pg_index registered_index
        JOIN pg_catalog.pg_class index_relation ON index_relation.oid=registered_index.indexrelid
        JOIN pg_catalog.pg_class table_relation ON table_relation.oid=registered_index.indrelid
        JOIN pg_catalog.pg_namespace namespace ON namespace.oid=index_relation.relnamespace
        WHERE namespace.nspname=current_schema()
    LOOP
        index_purpose:=CASE index_record.index_name
            WHEN 'iam_sessions_user_idx' THEN '按用户和到期时刻查询尚未撤销的浏览器会话'
            WHEN 'hosts_active_group_idx' THEN '按分组和主键分页查询未软删除主机，并检查有效分组成员'
            WHEN 'hosts_active_created_idx' THEN '按创建时间和主键分页查询未软删除主机'
            WHEN 'host_grants_user_idx' THEN '按用户及恢复代际定位主机授权'
            WHEN 'host_grants_role_idx' THEN '按角色及恢复代际定位主机授权'
            WHEN 'iam_user_roles_role_idx' THEN '反向定位角色成员，支持角色删除限制与权限失效'
            WHEN 'audit_events_trace_idx' THEN '按链路追踪标识和发生时间关联审计记录'
            WHEN 'audit_events_time_idx' THEN '按发生时间倒序及主键稳定分页审计'
            WHEN 'audit_events_actor_idx' THEN '按用户或系统主体查询近期审计记录'
            WHEN 'registration_credentials_host_idx' THEN '按主机和签发时间倒序查询注册凭据'
            WHEN 'registration_credentials_expiry_idx' THEN '仅定位ISSUED凭据的到期候选，支持终态清理'
            WHEN 'agents_host_idx' THEN '按所属主机及创建时间定位探针身份'
            WHEN 'agents_presence_idx' THEN '按在线状态和有效心跳时间扫描过期连接'
            WHEN 'agent_presence_outbox_pending_idx' THEN '按发生时刻有序扫描尚未成功发布的探针状态事件'
            WHEN 'metric_series_agent_idx' THEN '按探针与保留边界定位指标序列及清理候选'
            WHEN 'metric_receipts_pending_idx' THEN '仅按下次核对时刻扫描PENDING待决回执'
            WHEN 'metric_receipts_deadline_idx' THEN '仅按硬截止定位PENDING超时裁决候选'
            WHEN 'metric_receipts_cleanup_idx' THEN '仅按保护期和终结时刻扫描终态回执清理候选'
            WHEN 'metric_sample_point_idx' THEN '反向定位逻辑点的样本关联，支持显式有界依赖清理'
            WHEN 'metric_terminal_audits_expiry_idx' THEN '按到期时刻扫描指标终结聚合审计清理候选'
            WHEN 'metric_discard_summary_expiry_idx' THEN '按到期时刻扫描丢弃摘要，清理时显式删除样本明细'
            WHEN 'metric_input_audits_expiry_idx' THEN '按到期时刻扫描指标入口聚合审计清理候选'
            WHEN 'alert_rules_host_idx' THEN '按主机和主键查询未软删除的告警规则'
            WHEN 'alerts_active_fingerprint_idx' THEN '仅对未RESOLVED告警强制指纹唯一，防止同一活动告警重复创建'
            WHEN 'alerts_host_time_idx' THEN '按主机和开始时间倒序分页查询告警历史'
            WHEN 'alert_outbox_pending_idx' THEN '仅按下次尝试时刻扫描尚未发布完成的告警消息'
            WHEN 'alert_publish_attempts_pending_idx' THEN '仅按裁决截止定位尚未终结的AMQP发布尝试'
            WHEN 'host_operation_changes_host_idx' THEN '按主机和发生时间倒序分页查询安全变更摘要'
            WHEN 'diagnostic_evidence_host_idx' THEN '仅分页查询主机READY可读证据，按接收时间倒序'
            WHEN 'diagnostic_evidence_cleanup_idx' THEN '仅按下次清理时刻扫描尚未DELETED的证据对象'
            WHEN 'evidence_request_history_user_idx' THEN '按用户和请求时刻裁决用户证据请求限流窗口'
            WHEN 'evidence_request_history_host_idx' THEN '按主机和请求时刻裁决主机证据请求限流窗口'
            WHEN 'idx_namespace' THEN 'CosId官方租约索引，按发号命名空间查找机器节点'
            WHEN 'idx_instance_id' THEN 'CosId官方租约索引，按持有实例查找机器节点'
            ELSE CASE WHEN index_record.indisprimary THEN '主键索引，唯一定位记录并拒绝空键'
            WHEN index_record.indisunique THEN '唯一索引，维护业务身份或幂等组合唯一性'
            WHEN index_record.index_name LIKE 'logical_%' THEN '逻辑关联索引，支持服务事务父引用检查与有界依赖清理，不产生物理外键'
            ELSE '业务查询索引，支持按定义中的列顺序、排序方向及部分条件定位记录' END END;
        EXECUTE format('COMMENT ON INDEX %I.%I IS %L',index_record.nspname,index_record.index_name,
            index_record.table_name||'：'||index_purpose||'；完整定义：'||index_record.definition);
    END LOOP;
    IF to_regclass(format('%I.flyway_schema_history',current_schema())) IS NOT NULL THEN
        EXECUTE format('COMMENT ON TABLE %I.flyway_schema_history IS %L',current_schema(),'Flyway迁移管理历史；记录版本、校验和、执行结果及耗时；不是业务实体表');
        FOR history_column IN SELECT * FROM (VALUES
            ('installed_rank','Flyway迁移安装顺序整数，作为管理记录主键'),
            ('version','Flyway版本迁移版本文本；可重复迁移或schema标记允许为空'),
            ('description','Flyway迁移描述文本，来自迁移资源名称'),
            ('type','Flyway迁移类型代码，如SQL或SCHEMA'),
            ('script','Flyway实际执行的迁移资源名称'),
            ('checksum','Flyway迁移资源校验和，用于检测历史文件变化'),
            ('installed_by','执行该迁移的数据库账号名称'),
            ('installed_on','Flyway记录的安装时间，使用管理表本身的时间戳类型'),
            ('execution_time','迁移执行耗时，单位毫秒'),
            ('success','迁移是否执行成功；由Flyway维护')
        ) AS descriptions(column_name,description)
        LOOP
            EXECUTE format('COMMENT ON COLUMN %I.flyway_schema_history.%I IS %L',current_schema(),history_column.column_name,history_column.description);
        END LOOP;
    END IF;
END $$;
