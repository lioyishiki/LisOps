CREATE TABLE agents (
    id uuid PRIMARY KEY,
    host_id uuid NOT NULL REFERENCES hosts(id) ON DELETE RESTRICT,
    binding_id uuid NOT NULL UNIQUE REFERENCES registration_bindings(id) ON DELETE RESTRICT,
    name varchar(128) NOT NULL CHECK (length(btrim(name)) > 0),
    platform varchar(16) NOT NULL CHECK (platform IN ('LINUX','WINDOWS')),
    capabilities text[] NOT NULL DEFAULT '{}',
    declared_capabilities text[] NOT NULL DEFAULT '{}',
    hostname varchar(253),
    agent_version varchar(64),
    secret_digest char(64) NOT NULL CHECK (secret_digest ~ '^[0-9a-f]{64}$'),
    credential_version bigint NOT NULL DEFAULT 1 CHECK (credential_version > 0),
    recovery_generation varchar(64) NOT NULL,
    status varchar(16) NOT NULL DEFAULT 'OFFLINE' CHECK (status IN ('ONLINE','OFFLINE','REVOKED')),
    connection_epoch bigint NOT NULL DEFAULT 0 CHECK (connection_epoch BETWEEN 0 AND 9007199254740991),
    gateway_id varchar(128),
    connection_id varchar(128),
    connection_credential_version bigint,
    last_valid_heartbeat_at timestamptz,
    disconnect_reason varchar(64) NOT NULL DEFAULT 'NEVER_CONNECTED',
    revoked_at timestamptz,
    created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CHECK ((status='REVOKED') = (revoked_at IS NOT NULL))
);
CREATE INDEX agents_host_idx ON agents(host_id,created_at,id);
CREATE INDEX agents_presence_idx ON agents(status,last_valid_heartbeat_at);

CREATE TABLE agent_epoch_allocator (
    singleton_id integer PRIMARY KEY CHECK (singleton_id=1),
    high_water bigint NOT NULL CHECK (high_water BETWEEN 0 AND 9007199254740991)
);
INSERT INTO agent_epoch_allocator(singleton_id,high_water) VALUES (1,0);

CREATE TABLE agent_epoch_allocations (
    request_id uuid PRIMARY KEY,
    agent_id uuid NOT NULL REFERENCES agents(id) ON DELETE RESTRICT,
    gateway_id varchar(128) NOT NULL,
    connection_id varchar(128) NOT NULL,
    recovery_generation varchar(64) NOT NULL,
    epoch bigint NOT NULL UNIQUE CHECK (epoch BETWEEN 1 AND 9007199254740991),
    created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (agent_id,gateway_id,connection_id,recovery_generation)
);

CREATE TABLE agent_presence_outbox (
    id uuid PRIMARY KEY,
    agent_id uuid NOT NULL REFERENCES agents(id) ON DELETE RESTRICT,
    connection_epoch bigint NOT NULL,
    status varchar(16) NOT NULL CHECK (status IN ('ONLINE','OFFLINE','REVOKED')),
    reason varchar(64) NOT NULL,
    occurred_at timestamptz NOT NULL,
    published_at timestamptz
);
CREATE INDEX agent_presence_outbox_pending_idx ON agent_presence_outbox(occurred_at,id) WHERE published_at IS NULL;
UPDATE foundation_schema_metadata SET schema_version='3' WHERE singleton_id=1;
