-- 指标数值唯一保存在 VictoriaMetrics。以下表只包含身份、摘要、时间、质量与状态。
CREATE TABLE metric_dimension_registrations (
    host_id uuid NOT NULL REFERENCES hosts(id),
    agent_id uuid NOT NULL REFERENCES agents(id),
    dimension varchar(16) NOT NULL CHECK (dimension IN ('mount','device')),
    alias varchar(64) NOT NULL CHECK (alias ~ '^[a-z][a-z0-9_]{0,63}$'),
    canonical_target varchar(512) NOT NULL,
    device_identity varchar(256) NOT NULL,
    filesystem_bytes bigint,
    registered_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (agent_id,dimension,alias),
    CHECK (filesystem_bytes IS NULL OR filesystem_bytes > 0)
);

CREATE TABLE metric_series_registry (
    series_key char(64) PRIMARY KEY,
    canonical_labels varchar(768) NOT NULL UNIQUE,
    host_id uuid NOT NULL REFERENCES hosts(id),
    agent_id uuid NOT NULL REFERENCES agents(id),
    metric varchar(128) NOT NULL,
    retain_until timestamptz NOT NULL,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp()
);
CREATE INDEX metric_series_agent_idx ON metric_series_registry(agent_id,retain_until);
CREATE TABLE metric_availability (
    series_key char(64) PRIMARY KEY REFERENCES metric_series_registry(series_key) ON DELETE CASCADE,
    collected_at bigint NOT NULL,
    received_at timestamptz NOT NULL,
    availability varchar(16) NOT NULL CHECK (availability IN ('AVAILABLE','UNAVAILABLE')),
    reason varchar(64),
    quality text[] NOT NULL,
    expires_at timestamptz NOT NULL,
    CHECK ((availability='UNAVAILABLE')=(reason IS NOT NULL))
);

-- 全局身份索引独立于每日分区和 sampleId，防止换关联或跨分区创建第二个逻辑点。
CREATE TABLE metric_point_keys (
    point_key char(64) PRIMARY KEY,
    series_key char(64) NOT NULL REFERENCES metric_series_registry(series_key),
    canonical_labels varchar(768) NOT NULL,
    collected_at bigint NOT NULL CHECK (collected_at > 0),
    content_hash char(64) NOT NULL,
    host_id uuid NOT NULL REFERENCES hosts(id),
    agent_id uuid NOT NULL REFERENCES agents(id),
    recovery_generation varchar(64) NOT NULL,
    credential_version bigint NOT NULL CHECK (credential_version > 0),
    first_received_at timestamptz NOT NULL,
    UNIQUE (point_key,first_received_at),
    UNIQUE (series_key,collected_at)
);

CREATE TABLE metric_receipts (
    point_key char(64) NOT NULL,
    first_received_at timestamptz NOT NULL,
    first_sample_age_ms bigint NOT NULL CHECK (first_sample_age_ms >= 0),
    quality text[] NOT NULL,
    status varchar(16) NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING','CONFIRMED','REJECTED')),
    reason varchar(64) NOT NULL DEFAULT 'AWAITING_VM',
    storage_outcome varchar(32) NOT NULL DEFAULT 'UNKNOWN'
        CHECK (storage_outcome IN ('UNKNOWN','MATCH','ABSENT_AT_CHECK','CONFLICT')),
    retry_until timestamptz NOT NULL,
    hard_deadline timestamptz NOT NULL,
    protect_until timestamptz NOT NULL,
    first_confirmed_at timestamptz,
    terminal_at timestamptz,
    row_version bigint NOT NULL DEFAULT 0,
    reconciliation_attempts integer NOT NULL DEFAULT 0,
    last_checked_at timestamptz,
    next_check_at timestamptz NOT NULL,
    PRIMARY KEY (point_key,first_received_at),
    FOREIGN KEY (point_key,first_received_at) REFERENCES metric_point_keys(point_key,first_received_at) ON DELETE CASCADE,
    CHECK (retry_until=first_received_at+interval '10 minutes'),
    CHECK (hard_deadline=first_received_at+interval '15 minutes'),
    CHECK (protect_until=first_received_at+interval '7 days 10 minutes'),
    CHECK ((status='PENDING')=(terminal_at IS NULL)),
    CHECK ((status='CONFIRMED')=(first_confirmed_at IS NOT NULL))
) PARTITION BY RANGE (first_received_at);
CREATE INDEX metric_receipts_pending_idx ON metric_receipts(next_check_at,point_key) WHERE status='PENDING';
CREATE INDEX metric_receipts_deadline_idx ON metric_receipts(hard_deadline,point_key) WHERE status='PENDING';
CREATE INDEX metric_receipts_cleanup_idx ON metric_receipts(protect_until,terminal_at,point_key) WHERE status<>'PENDING';
DO $$
DECLARE day_start date; partition_name text;
BEGIN
    FOR day_start IN SELECT (clock_timestamp() AT TIME ZONE 'UTC')::date + n FROM generate_series(-8,2) n LOOP
        partition_name := 'metric_receipts_' || to_char(day_start,'YYYYMMDD');
        EXECUTE format('CREATE TABLE %I PARTITION OF metric_receipts FOR VALUES FROM (%L) TO (%L)',
            partition_name,day_start::text || ' 00:00:00+00',(day_start+1)::text || ' 00:00:00+00');
    END LOOP;
END $$;

CREATE TABLE metric_sample_associations (
    agent_id uuid NOT NULL REFERENCES agents(id),
    sample_id uuid NOT NULL,
    point_key char(64) NOT NULL REFERENCES metric_point_keys(point_key) ON DELETE CASCADE,
    PRIMARY KEY (agent_id,sample_id)
);
CREATE INDEX metric_sample_point_idx ON metric_sample_associations(point_key);

CREATE TABLE metric_terminal_audits (
    agent_id uuid NOT NULL,
    audit_minute timestamptz NOT NULL,
    reason varchar(64) NOT NULL,
    status varchar(16) NOT NULL,
    storage_outcome varchar(32) NOT NULL,
    point_count bigint NOT NULL CHECK (point_count > 0),
    identity_digest char(64) NOT NULL,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    expires_at timestamptz NOT NULL DEFAULT clock_timestamp()+interval '7 days',
    PRIMARY KEY (agent_id,audit_minute,reason,status,storage_outcome)
);
CREATE INDEX metric_terminal_audits_expiry_idx ON metric_terminal_audits(expires_at);

CREATE TABLE metric_loss_generations (
    agent_id uuid PRIMARY KEY REFERENCES agents(id),
    spool_generation uuid NOT NULL,
    last_loss_seq bigint NOT NULL CHECK (last_loss_seq > 0),
    first_received_at timestamptz NOT NULL DEFAULT clock_timestamp()
);
CREATE TABLE metric_loss_generation_history (
    agent_id uuid NOT NULL REFERENCES agents(id),
    spool_generation uuid NOT NULL,
    retired_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY(agent_id,spool_generation)
);
CREATE TABLE metric_discard_summaries (
    agent_id uuid NOT NULL REFERENCES agents(id),
    spool_generation uuid NOT NULL,
    loss_seq bigint NOT NULL CHECK (loss_seq > 0),
    summary_hash char(64) NOT NULL,
    point_count integer NOT NULL CHECK (point_count BETWEEN 0 AND 200),
    reason varchar(64) NOT NULL,
    incomplete boolean NOT NULL,
    missing_summary_count bigint NOT NULL DEFAULT 0 CHECK (missing_summary_count BETWEEN 0 AND 9007199254740991),
    first_received_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    expires_at timestamptz NOT NULL DEFAULT clock_timestamp()+interval '24 hours',
    PRIMARY KEY (agent_id,spool_generation,loss_seq)
);
CREATE INDEX metric_discard_summary_expiry_idx ON metric_discard_summaries(expires_at);
CREATE TABLE metric_discard_points (
    agent_id uuid NOT NULL,
    spool_generation uuid NOT NULL,
    loss_seq bigint NOT NULL,
    sample_id uuid NOT NULL,
    point_key_hash char(64),
    PRIMARY KEY(agent_id,spool_generation,loss_seq,sample_id),
    FOREIGN KEY(agent_id,spool_generation,loss_seq) REFERENCES metric_discard_summaries(agent_id,spool_generation,loss_seq) ON DELETE CASCADE
);

CREATE TABLE metric_input_audits (
    agent_id uuid NOT NULL REFERENCES agents(id),
    audit_minute timestamptz NOT NULL,
    observation_count bigint NOT NULL CHECK (observation_count > 0),
    reason varchar(64) NOT NULL,
    identity_digest char(64) NOT NULL,
    expires_at timestamptz NOT NULL DEFAULT clock_timestamp()+interval '7 days',
    PRIMARY KEY(agent_id,audit_minute)
);
CREATE INDEX metric_input_audits_expiry_idx ON metric_input_audits(expires_at);

CREATE FUNCTION protect_metric_receipt() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.point_key<>OLD.point_key OR NEW.first_received_at<>OLD.first_received_at
        OR NEW.first_sample_age_ms<>OLD.first_sample_age_ms OR NEW.quality<>OLD.quality
        OR NEW.retry_until<>OLD.retry_until OR NEW.hard_deadline<>OLD.hard_deadline OR NEW.protect_until<>OLD.protect_until THEN
        RAISE EXCEPTION 'Metric receipt identity and deadlines are immutable' USING ERRCODE='23514';
    END IF;
    IF OLD.status<>'PENDING' AND NEW IS DISTINCT FROM OLD THEN
        RAISE EXCEPTION 'Metric terminal receipt is immutable' USING ERRCODE='23514';
    END IF;
    IF NEW.status='CONFIRMED' AND clock_timestamp()>=OLD.hard_deadline THEN
        RAISE EXCEPTION 'Metric confirmation deadline elapsed' USING ERRCODE='23514';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER metric_receipt_state_machine BEFORE UPDATE ON metric_receipts
    FOR EACH ROW EXECUTE FUNCTION protect_metric_receipt();

CREATE FUNCTION protect_metric_point_key() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'Metric point identity is immutable' USING ERRCODE='23514';
END $$;
CREATE TRIGGER metric_point_keys_immutable BEFORE UPDATE ON metric_point_keys
    FOR EACH ROW EXECUTE FUNCTION protect_metric_point_key();

UPDATE foundation_schema_metadata SET schema_version='4' WHERE singleton_id=1;
