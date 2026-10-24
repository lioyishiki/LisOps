CREATE TABLE iam_users (
    id uuid PRIMARY KEY,
    username varchar(64) NOT NULL UNIQUE CHECK (username ~ '^[a-z0-9][a-z0-9_.-]{2,63}$'),
    password_hash text NOT NULL CHECK (password_hash LIKE '$argon2id$v=19$%'),
    enabled boolean NOT NULL DEFAULT true,
    permission_version bigint NOT NULL DEFAULT 0 CHECK (permission_version >= 0),
    authentication_version bigint NOT NULL DEFAULT 0 CHECK (authentication_version >= 0),
    recovery_generation varchar(64) NOT NULL CHECK (length(recovery_generation) >= 43),
    login_failures integer NOT NULL DEFAULT 0 CHECK (login_failures >= 0),
    locked_until timestamptz,
    deleted_at timestamptz,
    created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE iam_sessions (
    session_id uuid PRIMARY KEY,
    user_id uuid NOT NULL REFERENCES iam_users(id) ON DELETE RESTRICT,
    recovery_generation varchar(64) NOT NULL CHECK (length(recovery_generation) >= 43),
    authentication_version bigint NOT NULL CHECK (authentication_version >= 0),
    created_at timestamptz NOT NULL,
    expires_at timestamptz NOT NULL CHECK (expires_at > created_at),
    revoked_at timestamptz
);
CREATE INDEX iam_sessions_user_idx ON iam_sessions(user_id, expires_at) WHERE revoked_at IS NULL;

CREATE TABLE iam_roles (
    id uuid PRIMARY KEY,
    code varchar(64) NOT NULL UNIQUE,
    name varchar(128) NOT NULL,
    builtin boolean NOT NULL DEFAULT false,
    created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE iam_user_roles (
    user_id uuid NOT NULL REFERENCES iam_users(id) ON DELETE CASCADE,
    role_id uuid NOT NULL REFERENCES iam_roles(id) ON DELETE RESTRICT,
    PRIMARY KEY (user_id, role_id)
);

CREATE TABLE iam_role_actions (
    role_id uuid NOT NULL REFERENCES iam_roles(id) ON DELETE CASCADE,
    action varchar(64) NOT NULL CHECK (action IN (
        'host:read', 'host:write', 'host:grant', 'group:read', 'group:write',
        'identity:manage', 'audit:read', 'credential:issue', 'credential:read', 'credential:revoke')),
    PRIMARY KEY (role_id, action)
);

INSERT INTO iam_roles (id, code, name, builtin) VALUES
    ('00000000-0000-0000-0000-000000000001', 'ADMIN', '管理员', true),
    ('00000000-0000-0000-0000-000000000002', 'OPERATOR', '运维人员', true),
    ('00000000-0000-0000-0000-000000000003', 'VIEWER', '只读人员', true);

INSERT INTO iam_role_actions (role_id, action)
SELECT '00000000-0000-0000-0000-000000000001'::uuid, action FROM unnest(ARRAY[
    'host:read', 'host:write', 'host:grant', 'group:read', 'group:write',
    'identity:manage', 'audit:read', 'credential:issue', 'credential:read', 'credential:revoke']) AS action;
INSERT INTO iam_role_actions (role_id, action)
SELECT '00000000-0000-0000-0000-000000000002'::uuid, action FROM unnest(ARRAY[
    'host:read', 'host:write', 'group:read', 'group:write',
    'credential:issue', 'credential:read', 'credential:revoke']) AS action;
INSERT INTO iam_role_actions (role_id, action)
SELECT '00000000-0000-0000-0000-000000000003'::uuid, action FROM unnest(ARRAY[
    'host:read', 'group:read']) AS action;

CREATE TABLE host_groups (
    id uuid PRIMARY KEY,
    name varchar(128) NOT NULL UNIQUE CHECK (length(btrim(name)) > 0),
    version bigint NOT NULL DEFAULT 0 CHECK (version >= 0),
    created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE hosts (
    id uuid PRIMARY KEY,
    identifier varchar(64) NOT NULL UNIQUE,
    name varchar(128) NOT NULL,
    address varchar(253) NOT NULL,
    description varchar(1000) NOT NULL DEFAULT '',
    platform varchar(16) NOT NULL CHECK (platform IN ('LINUX', 'WINDOWS')),
    registration_status varchar(16) NOT NULL DEFAULT 'UNREGISTERED'
        CHECK (registration_status IN ('UNREGISTERED', 'REGISTERED')),
    group_id uuid REFERENCES host_groups(id) ON DELETE RESTRICT,
    version bigint NOT NULL DEFAULT 0 CHECK (version >= 0),
    deleted_at timestamptz,
    created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX hosts_active_group_idx ON hosts(group_id, id) WHERE deleted_at IS NULL;
CREATE INDEX hosts_active_created_idx ON hosts(created_at, id) WHERE deleted_at IS NULL;

CREATE TABLE host_grants (
    id uuid PRIMARY KEY,
    host_id uuid NOT NULL REFERENCES hosts(id) ON DELETE RESTRICT,
    user_id uuid REFERENCES iam_users(id) ON DELETE CASCADE,
    role_id uuid REFERENCES iam_roles(id) ON DELETE RESTRICT,
    recovery_generation varchar(64) NOT NULL CHECK (length(recovery_generation) >= 43),
    created_by uuid NOT NULL REFERENCES iam_users(id) ON DELETE RESTRICT,
    created_at timestamptz NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CHECK ((user_id IS NOT NULL)::integer + (role_id IS NOT NULL)::integer = 1),
    UNIQUE (host_id, user_id, recovery_generation),
    UNIQUE (host_id, role_id, recovery_generation)
);
CREATE INDEX host_grants_user_idx ON host_grants(user_id, recovery_generation, host_id);
CREATE INDEX host_grants_role_idx ON host_grants(role_id, recovery_generation, host_id);
CREATE INDEX iam_user_roles_role_idx ON iam_user_roles(role_id, user_id);

CREATE TABLE audit_events (
    id uuid PRIMARY KEY,
    occurred_at timestamptz NOT NULL,
    actor_id varchar(64) NOT NULL,
    action varchar(64) NOT NULL,
    target varchar(192) NOT NULL,
    outcome varchar(16) NOT NULL CHECK (outcome IN ('SUCCESS', 'DENIED', 'FAILURE')),
    trace_id varchar(32) NOT NULL,
    request_id varchar(64) NOT NULL,
    event_hash char(64) NOT NULL CHECK (event_hash ~ '^[0-9a-f]{64}$')
);
CREATE INDEX audit_events_trace_idx ON audit_events(trace_id, occurred_at, id);
CREATE INDEX audit_events_time_idx ON audit_events(occurred_at DESC, id);
CREATE INDEX audit_events_actor_idx ON audit_events(actor_id, occurred_at DESC);

CREATE FUNCTION protect_audit_events() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF current_user <> (SELECT pg_get_userbyid(relowner) FROM pg_class WHERE oid = TG_RELID) THEN
        RAISE EXCEPTION 'Audit records are immutable for application identities' USING ERRCODE = '42501';
    END IF;
    IF TG_OP = 'DELETE' THEN RETURN OLD; END IF;
    IF TG_OP = 'TRUNCATE' THEN RETURN NULL; END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER audit_events_immutable BEFORE UPDATE OR DELETE ON audit_events
    FOR EACH ROW EXECUTE FUNCTION protect_audit_events();
CREATE TRIGGER audit_events_no_truncate BEFORE TRUNCATE ON audit_events
    FOR EACH STATEMENT EXECUTE FUNCTION protect_audit_events();
REVOKE UPDATE, DELETE, TRUNCATE ON audit_events FROM PUBLIC;
DO $$
DECLARE application_role record;
BEGIN
    FOR application_role IN
        SELECT DISTINCT pg_get_userbyid(privilege.grantee) AS role_name
        FROM pg_class relation CROSS JOIN LATERAL aclexplode(relation.relacl) privilege
        WHERE relation.oid = 'audit_events'::regclass
          AND privilege.grantee NOT IN (0, relation.relowner)
    LOOP
        EXECUTE format('REVOKE UPDATE, DELETE, TRUNCATE ON audit_events FROM %I', application_role.role_name);
    END LOOP;
END;
$$;

CREATE TABLE registration_credentials (
    id uuid PRIMARY KEY,
    host_id uuid NOT NULL REFERENCES hosts(id) ON DELETE RESTRICT,
    secret_digest char(64) NOT NULL CHECK (secret_digest ~ '^[0-9a-f]{64}$'),
    recovery_generation varchar(64) NOT NULL CHECK (length(recovery_generation) >= 43),
    status varchar(16) NOT NULL DEFAULT 'ISSUED'
        CHECK (status IN ('ISSUED', 'CONSUMED', 'REVOKED', 'EXPIRED')),
    issued_by uuid NOT NULL REFERENCES iam_users(id) ON DELETE RESTRICT,
    issued_at timestamptz NOT NULL,
    expires_at timestamptz NOT NULL,
    consumed_at timestamptz,
    revoked_at timestamptz,
    UNIQUE (id, host_id),
    CHECK (expires_at = issued_at + interval '10 minutes'),
    CHECK ((status = 'CONSUMED') = (consumed_at IS NOT NULL)),
    CHECK ((status = 'REVOKED') = (revoked_at IS NOT NULL)),
    CHECK (consumed_at IS NULL OR (consumed_at >= issued_at AND consumed_at < expires_at)),
    CHECK (revoked_at IS NULL OR revoked_at >= issued_at)
);
CREATE INDEX registration_credentials_host_idx ON registration_credentials(host_id, issued_at DESC, id);
CREATE INDEX registration_credentials_expiry_idx ON registration_credentials(expires_at) WHERE status = 'ISSUED';

CREATE FUNCTION protect_registration_transition() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF OLD.status <> 'ISSUED' AND NEW.status <> OLD.status THEN
        RAISE EXCEPTION 'Registration credential is terminal' USING ERRCODE = '23514';
    END IF;
    IF NEW.id IS DISTINCT FROM OLD.id OR NEW.host_id IS DISTINCT FROM OLD.host_id
       OR NEW.secret_digest IS DISTINCT FROM OLD.secret_digest
       OR NEW.recovery_generation IS DISTINCT FROM OLD.recovery_generation
       OR NEW.issued_by IS DISTINCT FROM OLD.issued_by OR NEW.issued_at IS DISTINCT FROM OLD.issued_at
       OR NEW.expires_at IS DISTINCT FROM OLD.expires_at THEN
        RAISE EXCEPTION 'Registration credential metadata is immutable' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER registration_credentials_state_machine BEFORE UPDATE ON registration_credentials
    FOR EACH ROW EXECUTE FUNCTION protect_registration_transition();

CREATE TABLE registration_bindings (
    id uuid PRIMARY KEY,
    credential_id uuid NOT NULL UNIQUE REFERENCES registration_credentials(id) ON DELETE RESTRICT,
    host_id uuid NOT NULL REFERENCES hosts(id) ON DELETE RESTRICT,
    recovery_generation varchar(64) NOT NULL,
    bound_at timestamptz NOT NULL,
    UNIQUE (credential_id, host_id),
    FOREIGN KEY (credential_id, host_id) REFERENCES registration_credentials(id, host_id) ON DELETE RESTRICT
);

UPDATE foundation_schema_metadata SET schema_version = '2' WHERE singleton_id = 1;
