-- 仅接受 V1–V8 新建且未写业务数据的 schema；旧数据必须留在原 schema，禁止自动删除。
SELECT pg_catalog.pg_advisory_xact_lock(pg_catalog.hashtextextended(current_schema() || ':r09-entity-ids',0));
LOCK TABLE foundation_schema_metadata, foundation_records, foundation_events, iam_users, iam_sessions, iam_roles, iam_user_roles, iam_role_actions, host_groups, hosts, host_grants, audit_events, registration_credentials, registration_bindings, agents, agent_epoch_allocator, agent_epoch_allocations, agent_presence_outbox, metric_dimension_registrations, metric_series_registry, metric_availability, metric_point_keys, metric_receipts, metric_sample_associations, metric_terminal_audits, metric_loss_generations, metric_loss_generation_history, metric_discard_summaries, metric_discard_points, metric_input_audits, alert_rules, alert_rule_revisions, alert_evaluation_state, alerts, alert_events, alert_outbox, alert_publish_attempts, alert_consumer_inbox, alert_notifications, alert_consume_failures, host_operation_changes, diagnostic_evidence, evidence_quota_locks, evidence_request_history IN ACCESS EXCLUSIVE MODE;

DO $$
DECLARE business_table text; has_rows boolean;
BEGIN
    FOREACH business_table IN ARRAY ARRAY['foundation_records', 'foundation_events', 'iam_users', 'iam_sessions', 'iam_user_roles', 'host_groups', 'hosts', 'host_grants', 'audit_events', 'registration_credentials', 'registration_bindings', 'agents', 'agent_epoch_allocations', 'agent_presence_outbox', 'metric_dimension_registrations', 'metric_series_registry', 'metric_availability', 'metric_point_keys', 'metric_receipts', 'metric_sample_associations', 'metric_terminal_audits', 'metric_loss_generations', 'metric_loss_generation_history', 'metric_discard_summaries', 'metric_discard_points', 'metric_input_audits', 'alert_rules', 'alert_rule_revisions', 'alert_evaluation_state', 'alerts', 'alert_events', 'alert_outbox', 'alert_publish_attempts', 'alert_consumer_inbox', 'alert_notifications', 'alert_consume_failures', 'host_operation_changes', 'diagnostic_evidence', 'evidence_quota_locks', 'evidence_request_history'] LOOP
        EXECUTE format('SELECT EXISTS(SELECT 1 FROM %I.%I)',current_schema(),business_table) INTO has_rows;
        IF has_rows THEN
            RAISE EXCEPTION 'R09 requires a fresh schema: business table % is not empty; configure a new schema and retain the old data',business_table USING ERRCODE='55000';
        END IF;
    END LOOP;
    IF (SELECT count(*) FROM foundation_schema_metadata)<>1
      OR NOT EXISTS(SELECT 1 FROM foundation_schema_metadata WHERE singleton_id=1 AND schema_version='4')
      OR (SELECT count(*) FROM iam_roles)<>3 OR EXISTS(SELECT 1 FROM iam_roles WHERE NOT builtin OR
        (id,code,name) NOT IN (('00000000-0000-0000-0000-000000000001'::uuid,'ADMIN','管理员'),
        ('00000000-0000-0000-0000-000000000002'::uuid,'OPERATOR','运维人员'),
        ('00000000-0000-0000-0000-000000000003'::uuid,'VIEWER','只读人员')))
      OR (SELECT count(*) FROM iam_role_actions)<>34 OR EXISTS(SELECT 1 FROM iam_role_actions WHERE NOT (
        role_id='00000000-0000-0000-0000-000000000001'::uuid AND action=ANY(ARRAY[
            'host:read','host:write','host:grant','group:read','group:write','identity:manage','audit:read',
            'credential:issue','credential:read','credential:revoke','metric:read','alert:read','evidence:read',
            'metric:write','alert:write','alert:acknowledge']) OR
        role_id='00000000-0000-0000-0000-000000000002'::uuid AND action=ANY(ARRAY[
            'host:read','host:write','group:read','group:write','credential:issue','credential:read','credential:revoke',
            'metric:read','alert:read','evidence:read','metric:write','alert:write','alert:acknowledge']) OR
        role_id='00000000-0000-0000-0000-000000000003'::uuid AND action=ANY(ARRAY[
            'host:read','group:read','metric:read','alert:read','evidence:read'])))
      OR (SELECT count(*) FROM agent_epoch_allocator)<>1
      OR NOT EXISTS(SELECT 1 FROM agent_epoch_allocator WHERE singleton_id=1 AND high_water=0) THEN
        RAISE EXCEPTION 'R09 requires untouched installation seeds; configure a new schema and retain the old data' USING ERRCODE='55000';
    END IF;
END $$;

-- 只保留原关系的列清单以补齐索引；业务事务负责逻辑校验与显式清理，不重建物理外键。
CREATE TEMP TABLE r09_foreign_keys ON COMMIT DROP AS
SELECT relation.relname AS table_name,link.conname AS constraint_name,link.conkey AS column_numbers,
    ARRAY(SELECT attribute.attname::text FROM unnest(link.conkey) WITH ORDINALITY key_column(attnum,position)
        JOIN pg_catalog.pg_attribute attribute ON attribute.attrelid=link.conrelid AND attribute.attnum=key_column.attnum
        ORDER BY key_column.position) AS column_names
FROM pg_catalog.pg_constraint link JOIN pg_catalog.pg_class relation ON relation.oid=link.conrelid
JOIN pg_catalog.pg_namespace namespace ON namespace.oid=relation.relnamespace
WHERE namespace.nspname=current_schema() AND link.contype='f'
  AND relation.relname=ANY(ARRAY['foundation_schema_metadata', 'foundation_records', 'foundation_events', 'iam_users', 'iam_sessions', 'iam_roles', 'iam_user_roles', 'iam_role_actions', 'host_groups', 'hosts', 'host_grants', 'audit_events', 'registration_credentials', 'registration_bindings', 'agents', 'agent_epoch_allocator', 'agent_epoch_allocations', 'agent_presence_outbox', 'metric_dimension_registrations', 'metric_series_registry', 'metric_availability', 'metric_point_keys', 'metric_receipts', 'metric_sample_associations', 'metric_terminal_audits', 'metric_loss_generations', 'metric_loss_generation_history', 'metric_discard_summaries', 'metric_discard_points', 'metric_input_audits', 'alert_rules', 'alert_rule_revisions', 'alert_evaluation_state', 'alerts', 'alert_events', 'alert_outbox', 'alert_publish_attempts', 'alert_consumer_inbox', 'alert_notifications', 'alert_consume_failures', 'host_operation_changes', 'diagnostic_evidence', 'evidence_quota_locks', 'evidence_request_history']);
DO $$
DECLARE original_key record;
BEGIN
    IF (SELECT count(*) FROM r09_foreign_keys)<>58 THEN
        RAISE EXCEPTION 'R09 expected the complete V8 foreign-key set' USING ERRCODE='23514';
    END IF;
    FOR original_key IN SELECT * FROM r09_foreign_keys ORDER BY table_name,constraint_name LOOP
        EXECUTE format('ALTER TABLE %I.%I DROP CONSTRAINT %I',current_schema(),original_key.table_name,original_key.constraint_name);
    END LOOP;
END $$;

-- 只有三条安装角色需要临时转换；保留节点1023与运行节点0–511隔离，末尾不留下旧身份映射。
CREATE TEMP TABLE r09_builtin_role_ids(legacy_id uuid PRIMARY KEY,entity_id bigint NOT NULL UNIQUE) ON COMMIT DROP;
DO $$
DECLARE elapsed_millis bigint;
BEGIN
    elapsed_millis:=floor(extract(epoch FROM clock_timestamp())*1000)::bigint-1735689600000;
    IF elapsed_millis<0 OR elapsed_millis>=2199023255552 THEN
        RAISE EXCEPTION 'R09 snowflake timestamp is outside the 41-bit epoch' USING ERRCODE='22003';
    END IF;
    INSERT INTO r09_builtin_role_ids
    SELECT id,((elapsed_millis<<22) | (1023::bigint<<12) | (row_number() OVER(ORDER BY code)-1)) FROM iam_roles;
END $$;
CREATE FUNCTION pg_temp.r09_builtin_role_id(old_identity uuid) RETURNS bigint LANGUAGE plpgsql STABLE STRICT AS $$
DECLARE role_identity bigint;
BEGIN
    SELECT entity_id INTO STRICT role_identity FROM r09_builtin_role_ids WHERE legacy_id=old_identity;
    RETURN role_identity;
END $$;

-- 安全随机会话和在途关联继续独立保存，实体主键由运行时发号器显式提供。
ALTER TABLE iam_sessions ADD COLUMN id bigint NOT NULL;
ALTER TABLE iam_sessions DROP CONSTRAINT iam_sessions_pkey, ADD PRIMARY KEY(id), ADD UNIQUE(session_id);
ALTER TABLE evidence_request_history RENAME COLUMN id TO correlation_id;
ALTER TABLE evidence_request_history ADD COLUMN id bigint NOT NULL;
ALTER TABLE evidence_request_history DROP CONSTRAINT evidence_request_history_pkey, ADD PRIMARY KEY(id), ADD UNIQUE(correlation_id);
ALTER TABLE foundation_records ALTER COLUMN id DROP IDENTITY;
ALTER TABLE foundation_records ALTER COLUMN id TYPE bigint USING NULL::bigint;

-- 已在同一锁内证明业务表为空；不尝试转换或兼容任何既有业务记录。
ALTER TABLE iam_users
    ALTER COLUMN id TYPE bigint USING NULL::bigint;
ALTER TABLE iam_sessions
    ALTER COLUMN user_id TYPE bigint USING NULL::bigint;
ALTER TABLE iam_roles
    ALTER COLUMN id TYPE bigint USING pg_temp.r09_builtin_role_id(id);
ALTER TABLE iam_user_roles
    ALTER COLUMN user_id TYPE bigint USING NULL::bigint,
    ALTER COLUMN role_id TYPE bigint USING pg_temp.r09_builtin_role_id(role_id);
ALTER TABLE iam_role_actions
    ALTER COLUMN role_id TYPE bigint USING pg_temp.r09_builtin_role_id(role_id);
ALTER TABLE host_groups
    ALTER COLUMN id TYPE bigint USING NULL::bigint;
ALTER TABLE hosts
    ALTER COLUMN group_id TYPE bigint USING NULL::bigint,
    ALTER COLUMN id TYPE bigint USING NULL::bigint;
ALTER TABLE host_grants
    ALTER COLUMN host_id TYPE bigint USING NULL::bigint,
    ALTER COLUMN user_id TYPE bigint USING NULL::bigint,
    ALTER COLUMN role_id TYPE bigint USING pg_temp.r09_builtin_role_id(role_id),
    ALTER COLUMN created_by TYPE bigint USING NULL::bigint,
    ALTER COLUMN id TYPE bigint USING NULL::bigint;
ALTER TABLE audit_events
    ALTER COLUMN id TYPE bigint USING NULL::bigint;
ALTER TABLE registration_credentials
    ALTER COLUMN host_id TYPE bigint USING NULL::bigint,
    ALTER COLUMN issued_by TYPE bigint USING NULL::bigint,
    ALTER COLUMN id TYPE bigint USING NULL::bigint;
ALTER TABLE registration_bindings
    ALTER COLUMN credential_id TYPE bigint USING NULL::bigint,
    ALTER COLUMN host_id TYPE bigint USING NULL::bigint,
    ALTER COLUMN id TYPE bigint USING NULL::bigint;
ALTER TABLE agents
    ALTER COLUMN host_id TYPE bigint USING NULL::bigint,
    ALTER COLUMN binding_id TYPE bigint USING NULL::bigint,
    ALTER COLUMN id TYPE bigint USING NULL::bigint;
ALTER TABLE agent_epoch_allocations
    ALTER COLUMN agent_id TYPE bigint USING NULL::bigint;
ALTER TABLE agent_presence_outbox
    ALTER COLUMN agent_id TYPE bigint USING NULL::bigint,
    ALTER COLUMN id TYPE bigint USING NULL::bigint;
ALTER TABLE metric_dimension_registrations
    ALTER COLUMN host_id TYPE bigint USING NULL::bigint,
    ALTER COLUMN agent_id TYPE bigint USING NULL::bigint;
ALTER TABLE metric_series_registry
    ALTER COLUMN host_id TYPE bigint USING NULL::bigint,
    ALTER COLUMN agent_id TYPE bigint USING NULL::bigint;
ALTER TABLE metric_point_keys
    ALTER COLUMN host_id TYPE bigint USING NULL::bigint,
    ALTER COLUMN agent_id TYPE bigint USING NULL::bigint;
ALTER TABLE metric_sample_associations
    ALTER COLUMN agent_id TYPE bigint USING NULL::bigint;
ALTER TABLE metric_terminal_audits
    ALTER COLUMN agent_id TYPE bigint USING NULL::bigint;
ALTER TABLE metric_loss_generations
    ALTER COLUMN agent_id TYPE bigint USING NULL::bigint;
ALTER TABLE metric_loss_generation_history
    ALTER COLUMN agent_id TYPE bigint USING NULL::bigint;
ALTER TABLE metric_discard_summaries
    ALTER COLUMN agent_id TYPE bigint USING NULL::bigint;
ALTER TABLE metric_discard_points
    ALTER COLUMN agent_id TYPE bigint USING NULL::bigint;
ALTER TABLE metric_input_audits
    ALTER COLUMN agent_id TYPE bigint USING NULL::bigint;
ALTER TABLE alert_rules
    ALTER COLUMN host_id TYPE bigint USING NULL::bigint,
    ALTER COLUMN agent_id TYPE bigint USING NULL::bigint,
    ALTER COLUMN id TYPE bigint USING NULL::bigint;
ALTER TABLE alert_rule_revisions
    ALTER COLUMN rule_id TYPE bigint USING NULL::bigint;
ALTER TABLE alert_evaluation_state
    ALTER COLUMN rule_id TYPE bigint USING NULL::bigint,
    ALTER COLUMN active_alert_id TYPE bigint USING NULL::bigint,
    ALTER COLUMN no_data_alert_id TYPE bigint USING NULL::bigint;
ALTER TABLE alerts
    ALTER COLUMN rule_id TYPE bigint USING NULL::bigint,
    ALTER COLUMN host_id TYPE bigint USING NULL::bigint,
    ALTER COLUMN agent_id TYPE bigint USING NULL::bigint,
    ALTER COLUMN acknowledged_by TYPE bigint USING NULL::bigint,
    ALTER COLUMN id TYPE bigint USING NULL::bigint;
ALTER TABLE alert_events
    ALTER COLUMN alert_id TYPE bigint USING NULL::bigint,
    ALTER COLUMN host_id TYPE bigint USING NULL::bigint,
    ALTER COLUMN id TYPE bigint USING NULL::bigint;
ALTER TABLE alert_outbox
    ALTER COLUMN event_id TYPE bigint USING NULL::bigint,
    ALTER COLUMN current_attempt TYPE bigint USING NULL::bigint;
ALTER TABLE alert_publish_attempts
    ALTER COLUMN event_id TYPE bigint USING NULL::bigint,
    ALTER COLUMN id TYPE bigint USING NULL::bigint;
ALTER TABLE alert_consumer_inbox
    ALTER COLUMN event_id TYPE bigint USING NULL::bigint;
ALTER TABLE alert_notifications
    ALTER COLUMN event_id TYPE bigint USING NULL::bigint,
    ALTER COLUMN user_id TYPE bigint USING NULL::bigint,
    ALTER COLUMN host_id TYPE bigint USING NULL::bigint,
    ALTER COLUMN alert_id TYPE bigint USING NULL::bigint,
    ALTER COLUMN id TYPE bigint USING NULL::bigint;
ALTER TABLE alert_consume_failures
    ALTER COLUMN event_id TYPE bigint USING NULL::bigint;
ALTER TABLE host_operation_changes
    ALTER COLUMN host_id TYPE bigint USING NULL::bigint,
    ALTER COLUMN actor_id TYPE bigint USING NULL::bigint,
    ALTER COLUMN id TYPE bigint USING NULL::bigint;
ALTER TABLE diagnostic_evidence
    ALTER COLUMN host_id TYPE bigint USING NULL::bigint,
    ALTER COLUMN agent_id TYPE bigint USING NULL::bigint,
    ALTER COLUMN owner_id TYPE bigint USING NULL::bigint,
    ALTER COLUMN id TYPE bigint USING NULL::bigint;
ALTER TABLE evidence_request_history
    ALTER COLUMN user_id TYPE bigint USING NULL::bigint,
    ALTER COLUMN host_id TYPE bigint USING NULL::bigint;
ALTER TABLE foundation_records ADD CONSTRAINT foundation_records_id_positive CHECK(id>0);
ALTER TABLE iam_users ADD CONSTRAINT iam_users_id_positive CHECK(id>0);
ALTER TABLE iam_roles ADD CONSTRAINT iam_roles_id_positive CHECK(id>0);
ALTER TABLE host_groups ADD CONSTRAINT host_groups_id_positive CHECK(id>0);
ALTER TABLE hosts ADD CONSTRAINT hosts_id_positive CHECK(id>0);
ALTER TABLE host_grants ADD CONSTRAINT host_grants_id_positive CHECK(id>0);
ALTER TABLE audit_events ADD CONSTRAINT audit_events_id_positive CHECK(id>0);
ALTER TABLE registration_credentials ADD CONSTRAINT registration_credentials_id_positive CHECK(id>0);
ALTER TABLE registration_bindings ADD CONSTRAINT registration_bindings_id_positive CHECK(id>0);
ALTER TABLE agents ADD CONSTRAINT agents_id_positive CHECK(id>0);
ALTER TABLE agent_presence_outbox ADD CONSTRAINT agent_presence_outbox_id_positive CHECK(id>0);
ALTER TABLE alert_rules ADD CONSTRAINT alert_rules_id_positive CHECK(id>0);
ALTER TABLE alerts ADD CONSTRAINT alerts_id_positive CHECK(id>0);
ALTER TABLE alert_events ADD CONSTRAINT alert_events_id_positive CHECK(id>0);
ALTER TABLE alert_publish_attempts ADD CONSTRAINT alert_publish_attempts_id_positive CHECK(id>0);
ALTER TABLE alert_notifications ADD CONSTRAINT alert_notifications_id_positive CHECK(id>0);
ALTER TABLE host_operation_changes ADD CONSTRAINT host_operation_changes_id_positive CHECK(id>0);
ALTER TABLE diagnostic_evidence ADD CONSTRAINT diagnostic_evidence_id_positive CHECK(id>0);
ALTER TABLE iam_sessions ADD CONSTRAINT iam_sessions_id_positive CHECK(id>0);
ALTER TABLE evidence_request_history ADD CONSTRAINT evidence_request_history_id_positive CHECK(id>0);

-- 复用现有完整 B-tree 前缀索引；补齐缺项以支持服务层的父引用检查和有界依赖清理。
DO $$
DECLARE logical_relation record; index_name text; indexed_columns text;
BEGIN
    FOR logical_relation IN SELECT DISTINCT table_name,column_numbers,column_names FROM r09_foreign_keys ORDER BY table_name,column_names LOOP
        IF NOT EXISTS(
            SELECT 1 FROM pg_catalog.pg_index registered_index
            JOIN pg_catalog.pg_class index_relation ON index_relation.oid=registered_index.indexrelid
            JOIN pg_catalog.pg_am index_method ON index_method.oid=index_relation.relam
            WHERE registered_index.indrelid=to_regclass(format('%I.%I',current_schema(),logical_relation.table_name))
              AND registered_index.indisvalid AND registered_index.indisready AND registered_index.indpred IS NULL
              AND registered_index.indexprs IS NULL AND index_method.amname='btree'
              AND registered_index.indnkeyatts>=cardinality(logical_relation.column_numbers)
              AND logical_relation.column_numbers=(SELECT array_agg(index_column.attnum ORDER BY index_column.position)
                  FROM unnest(registered_index.indkey::smallint[]) WITH ORDINALITY index_column(attnum,position)
                  WHERE index_column.position<=cardinality(logical_relation.column_numbers))
        ) THEN
            index_name:='logical_'||left(logical_relation.table_name,35)||'_'||left(md5(array_to_string(logical_relation.column_names,',')),8)||'_idx';
            SELECT string_agg(format('%I',column_name),',') INTO indexed_columns FROM unnest(logical_relation.column_names) column_name;
            EXECUTE format('CREATE INDEX %I ON %I.%I (%s)',index_name,current_schema(),logical_relation.table_name,indexed_columns);
        END IF;
    END LOOP;
    IF EXISTS(SELECT 1 FROM pg_catalog.pg_constraint link JOIN pg_catalog.pg_namespace namespace ON namespace.oid=link.connamespace
        WHERE namespace.nspname=current_schema() AND link.contype='f') THEN
        RAISE EXCEPTION 'R09 physical foreign keys must not remain' USING ERRCODE='23514';
    END IF;
END $$;

-- 表结构取自 CosId 4.1.1 PostgreSqlDialect；节点申请、续租、回收由官方 JDBC lease store 执行。
CREATE TABLE cosid_machine (
    name varchar(100) NOT NULL,
    namespace varchar(100) NOT NULL,
    machine_id integer NOT NULL DEFAULT 0,
    last_timestamp bigint NOT NULL DEFAULT 0,
    instance_id varchar(100) NOT NULL DEFAULT '',
    distribute_time bigint NOT NULL DEFAULT 0,
    revert_time bigint NOT NULL DEFAULT 0,
    stable smallint NOT NULL DEFAULT 0,
    renew_time bigint NOT NULL DEFAULT 0,
    watermark bigint NOT NULL DEFAULT 0,
    lease_version bigint NOT NULL DEFAULT 0,
    CONSTRAINT cosid_machine_pk PRIMARY KEY(name)
);
CREATE INDEX idx_namespace ON cosid_machine(namespace);
CREATE INDEX idx_instance_id ON cosid_machine(instance_id);
UPDATE foundation_schema_metadata SET schema_version='9' WHERE singleton_id=1;
DROP FUNCTION pg_temp.r09_builtin_role_id(uuid);
DROP TABLE r09_builtin_role_ids,r09_foreign_keys;
