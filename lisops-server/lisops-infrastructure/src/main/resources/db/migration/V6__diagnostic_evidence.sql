CREATE TABLE host_operation_changes (
    id uuid PRIMARY KEY, host_id uuid NOT NULL REFERENCES hosts(id), actor_id uuid NOT NULL REFERENCES iam_users(id),
    action varchar(64) NOT NULL, outcome varchar(16) NOT NULL CHECK(outcome IN ('SUCCESS','FAILURE','DENIED')),
    correlation_id varchar(128) NOT NULL, safe_fields jsonb NOT NULL,
    occurred_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    received_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX host_operation_changes_host_idx ON host_operation_changes(host_id,occurred_at DESC,id);
CREATE TABLE diagnostic_evidence (
    id uuid PRIMARY KEY, host_id uuid NOT NULL REFERENCES hosts(id), agent_id uuid REFERENCES agents(id),
    connection_epoch bigint NOT NULL CHECK(connection_epoch>=0), correlation_id uuid NOT NULL UNIQUE,
    evidence_type varchar(32) NOT NULL, source varchar(128) NOT NULL,
    collected_at timestamptz NOT NULL, received_at timestamptz NOT NULL,
    expires_at timestamptz NOT NULL CHECK(expires_at=received_at+interval '604800 seconds'),
    owner_id uuid NOT NULL REFERENCES iam_users(id), authorization_scope jsonb NOT NULL,
    policy_version varchar(32) NOT NULL, object_key varchar(256) NOT NULL UNIQUE,
    object_size integer NOT NULL CHECK(object_size BETWEEN 1 AND 262144), sha256 char(64) NOT NULL,
    window_start timestamptz, window_end timestamptz, truncated boolean NOT NULL,
    quality text[] NOT NULL, status varchar(16) NOT NULL CHECK(status IN ('RESERVED','READY','DELETING','DELETED')),
    cleanup_attempts integer NOT NULL DEFAULT 0, next_cleanup_at timestamptz NOT NULL,
    cleanup_reason varchar(64), deleted_at timestamptz
);
CREATE INDEX diagnostic_evidence_host_idx ON diagnostic_evidence(host_id,received_at DESC,id) WHERE status='READY';
CREATE INDEX diagnostic_evidence_cleanup_idx ON diagnostic_evidence(next_cleanup_at,id) WHERE status<>'DELETED';
CREATE TABLE evidence_quota_locks (
    quota_key varchar(64) PRIMARY KEY, inflight_id uuid, inflight_until timestamptz
);
CREATE TABLE evidence_request_history (
    id uuid PRIMARY KEY, user_id uuid NOT NULL REFERENCES iam_users(id), host_id uuid NOT NULL REFERENCES hosts(id),
    requested_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX evidence_request_history_user_idx ON evidence_request_history(user_id,requested_at);
CREATE INDEX evidence_request_history_host_idx ON evidence_request_history(host_id,requested_at);
