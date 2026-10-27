ALTER TABLE iam_role_actions DROP CONSTRAINT iam_role_actions_action_check;
ALTER TABLE iam_role_actions ADD CONSTRAINT iam_role_actions_action_check CHECK (action IN (
    'host:read','host:write','host:grant','group:read','group:write','identity:manage','audit:read',
    'credential:issue','credential:read','credential:revoke','metric:read','metric:write',
    'alert:read','alert:write','alert:acknowledge','evidence:read'));
INSERT INTO iam_role_actions(role_id,action)
SELECT id, action FROM iam_roles CROSS JOIN unnest(ARRAY['metric:read','alert:read','evidence:read']) action
WHERE code IN ('ADMIN','OPERATOR','VIEWER') ON CONFLICT DO NOTHING;
INSERT INTO iam_role_actions(role_id,action)
SELECT id, action FROM iam_roles CROSS JOIN unnest(ARRAY['metric:write','alert:write','alert:acknowledge']) action
WHERE code IN ('ADMIN','OPERATOR') ON CONFLICT DO NOTHING;

CREATE TABLE alert_rules (
    id uuid PRIMARY KEY, host_id uuid NOT NULL REFERENCES hosts(id), agent_id uuid NOT NULL REFERENCES agents(id),
    name varchar(128) NOT NULL, metric varchar(128) NOT NULL, dimensions jsonb NOT NULL,
    trigger_operator varchar(4) NOT NULL CHECK (trigger_operator IN ('GT','GTE','LT','LTE')),
    trigger_threshold double precision NOT NULL CHECK (trigger_threshold NOT IN ('NaN','Infinity','-Infinity')),
    recovery_operator varchar(4) NOT NULL CHECK (recovery_operator IN ('GT','GTE','LT','LTE')),
    recovery_threshold double precision NOT NULL CHECK (recovery_threshold NOT IN ('NaN','Infinity','-Infinity')),
    severity varchar(16) NOT NULL CHECK (severity IN ('WARNING','CRITICAL')),
    enabled boolean NOT NULL, version bigint NOT NULL DEFAULT 0,
    created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP, deleted_at timestamptz
);
CREATE INDEX alert_rules_host_idx ON alert_rules(host_id,id) WHERE deleted_at IS NULL;
CREATE TABLE alert_rule_revisions (
    rule_id uuid NOT NULL REFERENCES alert_rules(id), version bigint NOT NULL,
    configuration jsonb NOT NULL, recorded_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY(rule_id,version)
);
CREATE TABLE alert_evaluation_state (
    rule_id uuid PRIMARY KEY REFERENCES alert_rules(id), rule_version bigint NOT NULL,
    watermark bigint NOT NULL DEFAULT 0, latest_eligible bigint NOT NULL DEFAULT 0,
    trigger_start bigint NOT NULL DEFAULT 0, trigger_count integer NOT NULL DEFAULT 0,
    recovery_start bigint NOT NULL DEFAULT 0, recovery_count integer NOT NULL DEFAULT 0,
    active_alert_id uuid, no_data_alert_id uuid, created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE TABLE alerts (
    id uuid PRIMARY KEY, rule_id uuid NOT NULL REFERENCES alert_rules(id), rule_version bigint NOT NULL,
    host_id uuid NOT NULL REFERENCES hosts(id), agent_id uuid NOT NULL REFERENCES agents(id),
    fingerprint char(64) NOT NULL, kind varchar(16) NOT NULL CHECK (kind IN ('THRESHOLD','NO_DATA')),
    status varchar(16) NOT NULL CHECK (status IN ('FIRING','ACKNOWLEDGED','RESOLVED')),
    severity varchar(16) NOT NULL, started_at timestamptz NOT NULL,
    resolved_at timestamptz, acknowledged_at timestamptz, acknowledged_by uuid REFERENCES iam_users(id),
    reason varchar(64) NOT NULL, CHECK ((status='RESOLVED') = (resolved_at IS NOT NULL))
);
CREATE UNIQUE INDEX alerts_active_fingerprint_idx ON alerts(fingerprint) WHERE status <> 'RESOLVED';
CREATE INDEX alerts_host_time_idx ON alerts(host_id,started_at DESC,id);
CREATE TABLE alert_events (
    id uuid PRIMARY KEY, alert_id uuid NOT NULL REFERENCES alerts(id), host_id uuid NOT NULL REFERENCES hosts(id),
    event_type varchar(16) NOT NULL CHECK (event_type IN ('TRIGGERED','RECOVERED')),
    occurred_at timestamptz NOT NULL, UNIQUE(alert_id,event_type)
);
CREATE TABLE alert_outbox (
    event_id uuid PRIMARY KEY REFERENCES alert_events(id), payload text NOT NULL,
    created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP, published_at timestamptz,
    attempt_no integer NOT NULL DEFAULT 0, retry_cycle_start integer NOT NULL DEFAULT 0,
    current_attempt uuid, lease_until timestamptz,
    next_attempt_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP, last_reason varchar(64),
    manual_review boolean NOT NULL DEFAULT false
);
CREATE INDEX alert_outbox_pending_idx ON alert_outbox(next_attempt_at,event_id) WHERE published_at IS NULL;
CREATE TABLE alert_publish_attempts (
    id uuid PRIMARY KEY, event_id uuid NOT NULL REFERENCES alert_outbox(event_id), attempt_no integer NOT NULL,
    channel_generation uuid NOT NULL, publish_sequence bigint NOT NULL,
    routing_key varchar(64) NOT NULL, body_hash char(64) NOT NULL,
    started_at timestamptz NOT NULL, deadline timestamptz NOT NULL, completed_at timestamptz,
    returned boolean NOT NULL DEFAULT false, confirmed boolean, reason varchar(64),
    UNIQUE(channel_generation,publish_sequence), UNIQUE(event_id,attempt_no)
);
CREATE TABLE alert_consumer_inbox (
    consumer_name varchar(64) NOT NULL, event_id uuid NOT NULL REFERENCES alert_events(id),
    received_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP, PRIMARY KEY(consumer_name,event_id)
);
CREATE INDEX alert_publish_attempts_pending_idx ON alert_publish_attempts(deadline,id) WHERE completed_at IS NULL;
CREATE TABLE alert_notifications (
    id uuid PRIMARY KEY, event_id uuid NOT NULL REFERENCES alert_events(id), user_id uuid NOT NULL REFERENCES iam_users(id),
    host_id uuid NOT NULL REFERENCES hosts(id), alert_id uuid NOT NULL REFERENCES alerts(id),
    event_type varchar(16) NOT NULL, occurred_at timestamptz NOT NULL,
    UNIQUE(event_id,user_id)
);
CREATE TABLE alert_consume_failures (
    event_id uuid PRIMARY KEY, attempts integer NOT NULL DEFAULT 0, next_attempt_at timestamptz,
    reason varchar(64) NOT NULL, manual_review boolean NOT NULL DEFAULT false,
    created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP
);
