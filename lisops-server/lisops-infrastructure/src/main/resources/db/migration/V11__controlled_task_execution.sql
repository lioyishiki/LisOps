-- P06 仅创建新业务表，实体使用 BIGINT 雪花身份，关联由应用事务校验。
ALTER TABLE iam_role_actions DROP CONSTRAINT iam_role_actions_action_check;
ALTER TABLE iam_role_actions ADD CONSTRAINT iam_role_actions_action_check CHECK (action IN (
    'host:read','host:write','host:grant','group:read','group:write','identity:manage','audit:read',
    'credential:issue','credential:read','credential:revoke','metric:read','metric:write',
    'alert:read','alert:write','alert:acknowledge','evidence:read',
    'task:read','task:create','task:approve','task:cancel','task:review',
    'schedule:read','schedule:write','schedule:approve'));
INSERT INTO iam_role_actions(role_id,action)
SELECT id,action FROM iam_roles CROSS JOIN unnest(ARRAY['task:read','schedule:read']) action
WHERE code IN ('ADMIN','OPERATOR','VIEWER') ON CONFLICT DO NOTHING;
INSERT INTO iam_role_actions(role_id,action)
SELECT id,action FROM iam_roles CROSS JOIN unnest(ARRAY['task:create','task:approve','task:cancel','task:review',
    'schedule:write','schedule:approve']) action WHERE code IN ('ADMIN','OPERATOR') ON CONFLICT DO NOTHING;

CREATE TABLE tasks (
    id bigint PRIMARY KEY CHECK(id>0), host_id bigint NOT NULL CHECK(host_id>0), owner_id bigint NOT NULL CHECK(owner_id>0),
    command_id varchar(64) NOT NULL, parameters jsonb NOT NULL, catalog_version integer NOT NULL CHECK(catalog_version=1),
    command_hash char(64) NOT NULL CHECK(command_hash ~ '^[0-9a-f]{64}$'), safe_retry boolean NOT NULL,
    timeout_seconds integer NOT NULL CHECK(timeout_seconds BETWEEN 1 AND 300),
    recovery_generation varchar(64) NOT NULL, idempotency_key varchar(128) NOT NULL,
    status varchar(16) NOT NULL CHECK(status IN ('CREATED','QUEUED','DISPATCHED','RUNNING','SUCCEEDED','FAILED','TIMED_OUT','CANCELLED')),
    attempt integer NOT NULL DEFAULT 1 CHECK(attempt BETWEEN 1 AND 100), version bigint NOT NULL DEFAULT 0 CHECK(version>=0),
    deadline timestamptz NOT NULL, cancel_requested boolean NOT NULL DEFAULT false,
    requires_manual_review boolean NOT NULL DEFAULT false, review_reason varchar(128),
    execution_released boolean NOT NULL DEFAULT true,
    agent_id bigint, connection_epoch bigint, started_at timestamptz, finished_at timestamptz,
    output_hash char(64), output_bytes integer NOT NULL DEFAULT 0 CHECK(output_bytes BETWEEN 0 AND 1048576),
    truncated boolean NOT NULL DEFAULT false,
    source_plan_id bigint, source_plan_version bigint, source_run_id bigint, scheduled_at_utc timestamptz,
    retry_of_task_id bigint, retry_of_attempt integer,
    created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP, updated_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE(owner_id,idempotency_key),
    CHECK((retry_of_task_id IS NULL AND retry_of_attempt IS NULL)
       OR (retry_of_task_id IS NOT NULL AND retry_of_task_id>0 AND retry_of_attempt IS NOT NULL
           AND retry_of_attempt BETWEEN 1 AND 99 AND attempt=retry_of_attempt+1)),
    CHECK((source_plan_id IS NULL AND source_plan_version IS NULL AND source_run_id IS NULL AND scheduled_at_utc IS NULL)
       OR (source_plan_id>0 AND source_plan_version>=0 AND source_run_id>0 AND scheduled_at_utc IS NOT NULL))
);
CREATE INDEX tasks_host_time_idx ON tasks(host_id,created_at DESC,id);
CREATE INDEX tasks_retry_source_idx ON tasks(retry_of_task_id,retry_of_attempt) WHERE retry_of_task_id IS NOT NULL;
CREATE INDEX tasks_deadline_idx ON tasks(deadline,id) WHERE status NOT IN ('SUCCEEDED','FAILED','TIMED_OUT','CANCELLED');
CREATE TABLE task_events (
    id bigint PRIMARY KEY CHECK(id>0), task_id bigint NOT NULL CHECK(task_id>0), event_type varchar(64) NOT NULL,
    reason varchar(1024) NOT NULL, actor_id bigint, occurred_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX task_events_task_idx ON task_events(task_id,id);
CREATE TRIGGER task_events_immutable BEFORE UPDATE OR DELETE ON task_events FOR EACH ROW EXECUTE FUNCTION protect_audit_events();
CREATE TRIGGER task_events_no_truncate BEFORE TRUNCATE ON task_events FOR EACH STATEMENT EXECUTE FUNCTION protect_audit_events();
REVOKE UPDATE,DELETE,TRUNCATE ON task_events FROM PUBLIC;
DO $$ DECLARE application_role record; BEGIN
    FOR application_role IN SELECT DISTINCT pg_get_userbyid(privilege.grantee) AS role_name
        FROM pg_class relation CROSS JOIN LATERAL aclexplode(relation.relacl) privilege
        WHERE relation.oid='task_events'::regclass AND privilege.grantee NOT IN (0,relation.relowner)
    LOOP
        EXECUTE format('REVOKE UPDATE,DELETE,TRUNCATE ON task_events FROM %I',application_role.role_name);
    END LOOP;
END $$;

CREATE TABLE task_approvals (
    id bigint PRIMARY KEY CHECK(id>0), task_id bigint NOT NULL UNIQUE CHECK(task_id>0), approver_id bigint NOT NULL CHECK(approver_id>0),
    command_hash char(64) NOT NULL, catalog_version integer NOT NULL, task_version bigint NOT NULL,
    recovery_generation varchar(64) NOT NULL, expires_at timestamptz NOT NULL, consumed_at timestamptz NOT NULL,
    created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE TABLE task_outbox (
    event_id bigint PRIMARY KEY CHECK(event_id>0), task_id bigint NOT NULL CHECK(task_id>0), event_type varchar(32) NOT NULL DEFAULT 'EXECUTE',
    payload text NOT NULL, recovery_generation varchar(64) NOT NULL,
    attempt_no integer NOT NULL DEFAULT 0, retry_cycle_start integer NOT NULL DEFAULT 0, current_attempt bigint, lease_until timestamptz,
    next_attempt_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP, published_at timestamptz,
    manual_review boolean NOT NULL DEFAULT false, last_reason varchar(128), created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX task_outbox_due_idx ON task_outbox(next_attempt_at,event_id) WHERE published_at IS NULL AND NOT manual_review;
CREATE TABLE task_publish_attempts (
    id bigint PRIMARY KEY CHECK(id>0), event_id bigint NOT NULL CHECK(event_id>0), attempt_no integer NOT NULL,
    recovery_generation varchar(64) NOT NULL, channel_generation uuid, publish_sequence bigint,
    started_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP, completed_at timestamptz,
    returned boolean NOT NULL DEFAULT false, confirmed boolean, outcome varchar(128),
    UNIQUE(event_id,attempt_no)
);
CREATE TABLE task_outputs (
    task_id bigint NOT NULL CHECK(task_id>0), attempt integer NOT NULL CHECK(attempt>0),
    sequence bigint NOT NULL CHECK(sequence BETWEEN 0 AND 1023), stream varchar(8) NOT NULL CHECK(stream IN ('stdout','stderr')),
    text_content text NOT NULL CHECK(octet_length(text_content)<=16384), truncated boolean NOT NULL DEFAULT false,
    PRIMARY KEY(task_id,attempt,sequence)
);
CREATE TABLE task_execution_slots (
    task_id bigint PRIMARY KEY CHECK(task_id>0), host_id bigint NOT NULL UNIQUE CHECK(host_id>0),
    recovery_generation varchar(64) NOT NULL, attempt integer NOT NULL, acquired_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE TABLE task_results (
    task_id bigint NOT NULL CHECK(task_id>0), attempt integer NOT NULL CHECK(attempt>0),
    payload_hash char(64) NOT NULL, result_payload jsonb NOT NULL,
    PRIMARY KEY(task_id,attempt)
);
-- 一个固定数据库行串行化“全局最多十个”判定，不能用 Redis 锁代替执行权威。
CREATE TABLE task_dispatch_guard (singleton_id integer PRIMARY KEY CHECK(singleton_id=1));
INSERT INTO task_dispatch_guard(singleton_id) VALUES (1);

COMMENT ON TABLE tasks IS '受控任务：八状态、可信恢复代际及不可变调度来源';
COMMENT ON TABLE task_events IS '追加式任务生命周期与复核审计，业务角色不可修改或删除';
COMMENT ON TABLE task_approvals IS '独立审批的命令快照与一次消费事实';
COMMENT ON TABLE task_outbox IS '与任务同事务的持久消息意图，发布未知时不得删除';
COMMENT ON TABLE task_publish_attempts IS '每次网络发布独立身份、通道坐标和联合确认结果';
COMMENT ON TABLE task_outputs IS '已脱敏任务输出块，单任务两流共享一MiB预算';
COMMENT ON TABLE task_execution_slots IS '权威执行占位，未知结果不得释放以防双跑';
COMMENT ON TABLE task_dispatch_guard IS '全局执行并发预算事务锁';
COMMENT ON TABLE task_results IS '不可变执行结果与完整摘要，重复结果必须完全一致';

-- 所有新增列都提供中文用途，避免未来维护依赖仅在应用代码中的解释。
DO $$ DECLARE column_entry record; BEGIN
    FOR column_entry IN SELECT table_name,column_name FROM information_schema.columns
        WHERE table_schema=current_schema() AND table_name IN ('tasks','task_events','task_approvals','task_outbox',
            'task_publish_attempts','task_outputs','task_execution_slots','task_dispatch_guard','task_results')
    LOOP
        EXECUTE format('COMMENT ON COLUMN %I.%I IS %L', column_entry.table_name,column_entry.column_name,
            CASE column_entry.column_name
              WHEN 'id' THEN '实体雪花主键，正BIGINT'
              WHEN 'task_id' THEN '逻辑关联任务雪花主键，无物理外键'
              WHEN 'host_id' THEN '逻辑关联授权主机雪花主键'
              WHEN 'recovery_generation' THEN '创建时绑定的外部可信恢复代际，不得批量换代'
              WHEN 'requires_manual_review' THEN '执行效果未知时必须人工复核，不代表未发生副作用'
              WHEN 'execution_released' THEN '已确认未启动或可信终止才允许释放执行占位'
              WHEN 'command_hash' THEN '服务端根据命令目录和参数计算的SHA256摘要'
              WHEN 'retry_of_task_id' THEN '显式安全重试的原任务逻辑主键，原任务状态不可回退'
              WHEN 'retry_of_attempt' THEN '原任务的执行序号，新意图必须重新独立审批'
              WHEN 'sequence' THEN '同执行attempt从零递增的输出块索引'
              ELSE '任务执行字段：'||column_entry.column_name END);
    END LOOP;
END $$;
