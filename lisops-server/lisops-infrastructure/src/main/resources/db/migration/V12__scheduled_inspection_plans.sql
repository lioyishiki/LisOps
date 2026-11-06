-- 定时巡检仅复用受控任务执行链；实体关联由业务事务校验，不建立物理外键。
CREATE TABLE schedule_runtime_metadata (
    singleton_id smallint PRIMARY KEY CHECK(singleton_id=1), tzdb_version varchar(32) NOT NULL CHECK(length(tzdb_version)>0),
    installed_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE TABLE schedule_plan (
    id bigint PRIMARY KEY CHECK(id>0), owner_id bigint NOT NULL CHECK(owner_id>0),
    configuration jsonb NOT NULL CHECK(jsonb_typeof(configuration)='object'),
    version bigint NOT NULL DEFAULT 0 CHECK(version>=0), plan_hash varchar(64) NOT NULL CHECK(plan_hash ~ '^[a-f0-9]{64}$'),
    catalog_version integer NOT NULL CHECK(catalog_version>0), command_hash varchar(64) NOT NULL CHECK(command_hash ~ '^[a-f0-9]{64}$'),
    recovery_generation varchar(128) NOT NULL CHECK(length(recovery_generation)>0), enabled boolean NOT NULL DEFAULT false,
    next_fire_at timestamptz NOT NULL, blocked_reason varchar(128), deleted_at timestamptz,
    lease_owner varchar(128), lease_until timestamptz, fencing_token bigint NOT NULL DEFAULT 0 CHECK(fencing_token>=0),
    created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP, updated_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CHECK((lease_owner IS NULL)=(lease_until IS NULL)),
    CHECK(jsonb_typeof(configuration->'hostIds')='array' AND jsonb_array_length(configuration->'hostIds') BETWEEN 1 AND 11)
);
CREATE INDEX schedule_plan_due_idx ON schedule_plan(next_fire_at,id) WHERE enabled AND deleted_at IS NULL;
CREATE INDEX schedule_plan_owner_idx ON schedule_plan(owner_id,id);

CREATE TABLE schedule_plan_revision (
    plan_id bigint NOT NULL CHECK(plan_id>0), plan_version bigint NOT NULL CHECK(plan_version>=0),
    configuration jsonb NOT NULL, plan_hash varchar(64) NOT NULL CHECK(plan_hash ~ '^[a-f0-9]{64}$'),
    catalog_version integer NOT NULL CHECK(catalog_version>0), command_hash varchar(64) NOT NULL CHECK(command_hash ~ '^[a-f0-9]{64}$'),
    recovery_generation varchar(128) NOT NULL CHECK(length(recovery_generation)>0),
    created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP, PRIMARY KEY(plan_id,plan_version)
);
CREATE TABLE schedule_approval (
    id bigint PRIMARY KEY CHECK(id>0), plan_id bigint NOT NULL CHECK(plan_id>0), plan_version bigint NOT NULL CHECK(plan_version>=0),
    plan_hash varchar(64) NOT NULL CHECK(plan_hash ~ '^[a-f0-9]{64}$'),
    policy varchar(32) NOT NULL CHECK(policy IN ('EACH_RUN','FIXED_PLAN_WINDOW')),
    approved_by bigint NOT NULL CHECK(approved_by>0), recovery_generation varchar(128) NOT NULL CHECK(length(recovery_generation)>0),
    window_start timestamptz NOT NULL, window_end timestamptz NOT NULL, expires_at timestamptz NOT NULL,
    scheduled_at_utc timestamptz, consumed_at timestamptz, revoked_at timestamptz,
    created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CHECK(window_end>window_start AND window_end<=window_start+INTERVAL '24 hours'),
    CHECK(expires_at>window_start AND expires_at<=window_end),
    CHECK((policy='EACH_RUN')=(scheduled_at_utc IS NOT NULL)),
    CHECK(policy='EACH_RUN' OR consumed_at IS NULL),
    CHECK(scheduled_at_utc IS NULL OR scheduled_at_utc>=window_start AND scheduled_at_utc<window_end)
);
CREATE INDEX schedule_approval_lookup_idx ON schedule_approval(plan_id,plan_version,expires_at) WHERE revoked_at IS NULL AND consumed_at IS NULL;

CREATE TABLE scheduled_run (
    id bigint PRIMARY KEY CHECK(id>0), plan_id bigint NOT NULL CHECK(plan_id>0), plan_version bigint NOT NULL CHECK(plan_version>=0),
    host_id bigint NOT NULL CHECK(host_id>0), scheduled_at_utc timestamptz NOT NULL, actual_at timestamptz NOT NULL,
    outcome varchar(32) NOT NULL CHECK(outcome IN ('CREATED','SKIPPED_MISFIRE','SKIPPED_OVERLAP','BLOCKED','RECOVERY_ISOLATED')),
    reason varchar(128) NOT NULL, task_id bigint CHECK(task_id>0), approval_id bigint CHECK(approval_id>0), skipped_count bigint NOT NULL DEFAULT 0 CHECK(skipped_count>=0),
    plan_hash varchar(64) NOT NULL CHECK(plan_hash ~ '^[a-f0-9]{64}$'),
    recovery_generation varchar(128) NOT NULL CHECK(length(recovery_generation)>0),
    UNIQUE(plan_id,scheduled_at_utc,host_id), CHECK(outcome='CREATED' OR task_id IS NULL),
    CHECK((task_id IS NULL)=(approval_id IS NULL))
);
CREATE INDEX scheduled_run_history_idx ON scheduled_run(plan_id,scheduled_at_utc DESC,host_id);
CREATE TABLE schedule_active_run (
    plan_id bigint NOT NULL CHECK(plan_id>0), host_id bigint NOT NULL CHECK(host_id>0),
    run_id bigint NOT NULL UNIQUE CHECK(run_id>0), task_id bigint NOT NULL UNIQUE CHECK(task_id>0),
    created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP, PRIMARY KEY(plan_id,host_id)
);

-- 即使应用账号误用SQL也不能修改不可变版本，审计继续复用既有追加式审计表。
CREATE FUNCTION reject_schedule_revision_change() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN RAISE EXCEPTION '计划历史版本只允许追加'; END;
$$;
CREATE TRIGGER schedule_revision_append_only BEFORE UPDATE OR DELETE ON schedule_plan_revision
    FOR EACH ROW EXECUTE FUNCTION reject_schedule_revision_change();

-- 审批内容不能被应用角色换写；只允许追加一次消耗和一次撤销事实。
CREATE FUNCTION protect_schedule_approval_snapshot() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP='DELETE' THEN RAISE EXCEPTION '计划审批只允许保留和追加状态'; END IF;
    IF (to_jsonb(NEW)-ARRAY['consumed_at','revoked_at']) IS DISTINCT FROM (to_jsonb(OLD)-ARRAY['consumed_at','revoked_at'])
       OR (OLD.consumed_at IS NOT NULL AND NEW.consumed_at IS DISTINCT FROM OLD.consumed_at)
       OR (OLD.revoked_at IS NOT NULL AND NEW.revoked_at IS DISTINCT FROM OLD.revoked_at) THEN
        RAISE EXCEPTION '计划审批快照不可修改，消耗和撤销不可反转';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER schedule_approval_snapshot_immutable BEFORE UPDATE OR DELETE ON schedule_approval
    FOR EACH ROW EXECUTE FUNCTION protect_schedule_approval_snapshot();

-- 初次同事务关联任务与原审批后，触发来源和关联均不可覆盖或删除。
CREATE FUNCTION protect_scheduled_run_source() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP='DELETE' THEN RAISE EXCEPTION '计划触发事实只允许追加'; END IF;
    IF (to_jsonb(NEW)-ARRAY['task_id','approval_id']) IS DISTINCT FROM (to_jsonb(OLD)-ARRAY['task_id','approval_id'])
       OR OLD.task_id IS NOT NULL OR OLD.approval_id IS NOT NULL
       OR NEW.task_id IS NULL OR NEW.approval_id IS NULL OR OLD.outcome<>'CREATED' THEN
        RAISE EXCEPTION '计划触发来源不可变，任务和审批只允许首次同时绑定';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER scheduled_run_source_immutable BEFORE UPDATE OR DELETE ON scheduled_run
    FOR EACH ROW EXECUTE FUNCTION protect_scheduled_run_source();

COMMENT ON TABLE schedule_runtime_metadata IS '调度集群tzdb版本单例，首节点固定，升级须显式维护并重新审批计划，节点不能自动覆盖';
COMMENT ON COLUMN schedule_runtime_metadata.singleton_id IS '固定单例自然键1，不是业务实体雪花主键';
COMMENT ON COLUMN schedule_runtime_metadata.tzdb_version IS '整个调度集群必须一致的真实JVM tzdb版本';
COMMENT ON COLUMN schedule_runtime_metadata.installed_at IS '集群版本首次固定的UTC时刻';
COMMENT ON TABLE schedule_plan IS '版本化只读巡检计划；默认禁用，修改停用并撤销旧审批，PG租约和栅栏负责多实例正确性';
COMMENT ON COLUMN schedule_plan.id IS '正BIGINT雪花计划主键，对外为十进制字符串';
COMMENT ON COLUMN schedule_plan.owner_id IS '真实计划创建人雪花ID，逻辑关联iam_users，每次触发重新验证权限';
COMMENT ON COLUMN schedule_plan.configuration IS '不可变版本配置，含显式主机、命令参数、六字段Cron、IANA/tzdb及有限审批策略';
COMMENT ON COLUMN schedule_plan.version IS '非负配置版本，修改必须CAS且新版本重新审批';
COMMENT ON COLUMN schedule_plan.plan_hash IS '服务端规范序列化计划、版本、owner和恢复代际后的SHA256摘要';
COMMENT ON COLUMN schedule_plan.catalog_version IS '创建或改版时命令目录版本，升级后旧计划须改版重新审批';
COMMENT ON COLUMN schedule_plan.command_hash IS '创建时的命令和严格参数摘要，运行时重新计算比较';
COMMENT ON COLUMN schedule_plan.recovery_generation IS '原始受信任恢复代际，旧意图只隔离而不自动换代';
COMMENT ON COLUMN schedule_plan.enabled IS '是否允许领取到期计划，新建默认false';
COMMENT ON COLUMN schedule_plan.next_fire_at IS '下次原始UTC触发水位，与触发决策及任务同事务推进';
COMMENT ON COLUMN schedule_plan.blocked_reason IS '固定拒绝或恢复隔离原因编码，不保存秘密和任意请求原文';
COMMENT ON COLUMN schedule_plan.deleted_at IS '逻辑删除UTC时刻，历史版本和已经启动的任务保留';
COMMENT ON COLUMN schedule_plan.lease_owner IS '领取实例的随机安全标识，不作为业务实体主键';
COMMENT ON COLUMN schedule_plan.lease_until IS '数据库时间计算的三十秒租约截止UTC时刻';
COMMENT ON COLUMN schedule_plan.fencing_token IS '每次领取或计划变更递增的栅栏，旧持有者不能提交';
COMMENT ON COLUMN schedule_plan.created_at IS '数据库创建UTC时刻';
COMMENT ON COLUMN schedule_plan.updated_at IS '最后一次配置或调度水位变化UTC时刻';
COMMENT ON TABLE schedule_plan_revision IS '只允许追加的计划历史版本，无物理外键，保存触发时配置与原始恢复代际';
COMMENT ON COLUMN schedule_plan_revision.plan_id IS '计划雪花ID逻辑关联';
COMMENT ON COLUMN schedule_plan_revision.plan_version IS '不可变配置版本，和计划ID组成自然唯一键';
COMMENT ON COLUMN schedule_plan_revision.configuration IS '触发解释所需的完整配置快照';
COMMENT ON COLUMN schedule_plan_revision.plan_hash IS '该精确版本的服务端SHA256摘要';
COMMENT ON COLUMN schedule_plan_revision.catalog_version IS '该计划版本绑定的命令目录版本';
COMMENT ON COLUMN schedule_plan_revision.command_hash IS '该计划版本绑定的命令参数摘要';
COMMENT ON COLUMN schedule_plan_revision.recovery_generation IS '该版本创建时可信恢复代际';
COMMENT ON COLUMN schedule_plan_revision.created_at IS '版本保存UTC时刻';
COMMENT ON TABLE schedule_approval IS '独立审批人对精确计划版本的有限许可，逐次消耗或最长二十四小时窗口';
COMMENT ON COLUMN schedule_approval.id IS '正BIGINT雪花审批主键';
COMMENT ON COLUMN schedule_approval.plan_id IS '被批准计划雪花ID逻辑关联';
COMMENT ON COLUMN schedule_approval.plan_version IS '精确批准版本，改版后不可复用';
COMMENT ON COLUMN schedule_approval.plan_hash IS '批准的精确配置SHA256摘要';
COMMENT ON COLUMN schedule_approval.policy IS 'EACH_RUN逐次或FIXED_PLAN_WINDOW固定窗口';
COMMENT ON COLUMN schedule_approval.approved_by IS '独立审批人的雪花ID，禁止owner自批';
COMMENT ON COLUMN schedule_approval.recovery_generation IS '审批原始可信代际，每次触发重新核验';
COMMENT ON COLUMN schedule_approval.window_start IS '许可UTC窗口包含的起点';
COMMENT ON COLUMN schedule_approval.window_end IS '许可UTC窗口排除的终点，窗口最长二十四小时';
COMMENT ON COLUMN schedule_approval.expires_at IS '审批过期UTC时刻，到期等号边界拒绝执行';
COMMENT ON COLUMN schedule_approval.scheduled_at_utc IS '逐次审批绑定的唯一UTC时刻，固定窗口审批为空';
COMMENT ON COLUMN schedule_approval.consumed_at IS '逐次审批同事务消耗UTC时刻，窗口审批保持为空';
COMMENT ON COLUMN schedule_approval.revoked_at IS '停用、改版或删除使许可失效的UTC时刻';
COMMENT ON COLUMN schedule_approval.created_at IS '审批创建UTC时刻';
COMMENT ON TABLE scheduled_run IS '独立触发决策，唯一键不含版本，跳过或拒绝不创建执行任务';
COMMENT ON COLUMN scheduled_run.id IS '正BIGINT雪花触发记录主键';
COMMENT ON COLUMN scheduled_run.plan_id IS '计划雪花ID逻辑关联';
COMMENT ON COLUMN scheduled_run.plan_version IS '裁决时不可变计划版本，不参与触发去重';
COMMENT ON COLUMN scheduled_run.host_id IS '被裁决主机雪花ID逻辑关联';
COMMENT ON COLUMN scheduled_run.scheduled_at_utc IS '原始计划UTC时间，补触发也不改成实际时间';
COMMENT ON COLUMN scheduled_run.actual_at IS '实际裁决UTC时间，与原始时间分别显示';
COMMENT ON COLUMN scheduled_run.outcome IS '创建、漏触发跳过、重叠跳过、权限阻断或恢复隔离，独立于任务主状态';
COMMENT ON COLUMN scheduled_run.reason IS '固定裁决原因编码，无敏感内容';
COMMENT ON COLUMN scheduled_run.task_id IS '实际创建的任务雪花ID逻辑关联，跳过或阻断为空';
COMMENT ON COLUMN scheduled_run.approval_id IS '该任务实际消费的固定审批雪花ID，派发时沿此原始来源复验，不临时替换审批';
COMMENT ON COLUMN scheduled_run.skipped_count IS '本次汇总跳过的原始触发数量，不逐条补建历史任务';
COMMENT ON COLUMN scheduled_run.plan_hash IS '裁决绑定的精确版本摘要';
COMMENT ON COLUMN scheduled_run.recovery_generation IS '裁决原始可信恢复代际';
COMMENT ON TABLE schedule_active_run IS '同计划同主机活动占位，结果未知时保持，确认终止后幂等释放';
COMMENT ON COLUMN schedule_active_run.plan_id IS '计划雪花ID，与主机组成唯一活动键';
COMMENT ON COLUMN schedule_active_run.host_id IS '主机雪花ID逻辑关联';
COMMENT ON COLUMN schedule_active_run.run_id IS '占位所属唯一触发雪花ID逻辑关联';
COMMENT ON COLUMN schedule_active_run.task_id IS '占位所属唯一任务雪花ID逻辑关联';
COMMENT ON COLUMN schedule_active_run.created_at IS '占位创建UTC时刻';
