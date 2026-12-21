-- Phase 4: Append-only immutable observability content access audit trail.
-- Records every high-privilege inspection of another user's turn context payload
-- (tianji:agent:context:read-content) or long-term memory entries (tianji:agent:memory:audit),
-- enforcing mandatory written justification (>= 8 chars) and exposing "Who viewed my content"
-- to the inspected user. tianji_runtime holds SELECT and INSERT only (no UPDATE or DELETE).

CREATE TABLE tianji_agent.agent_observability_access_audit (
    audit_id bigserial PRIMARY KEY,
    tenant_id bigint NOT NULL CONSTRAINT obs_access_audit_tenant_positive CHECK (tenant_id > 0),
    viewer_subject varchar(256) COLLATE "C" NOT NULL CONSTRAINT obs_access_audit_viewer_nonempty CHECK (length(btrim(viewer_subject)) > 0),
    viewer_staff_id bigint,
    target_owner_issuer char(64) COLLATE "C" NOT NULL CONSTRAINT obs_access_audit_issuer_hash CHECK (target_owner_issuer ~ '^[0-9a-f]{64}$'),
    target_owner_type varchar(16) COLLATE "C" NOT NULL CONSTRAINT obs_access_audit_owner_type CHECK (target_owner_type IN ('USER', 'TEAM', 'SERVICE', 'APPLICATION')),
    target_owner_id varchar(256) COLLATE "C" NOT NULL CONSTRAINT obs_access_audit_owner_id CHECK (length(btrim(target_owner_id)) > 0),
    resource_kind varchar(32) COLLATE "C" NOT NULL CONSTRAINT obs_access_audit_kind CHECK (resource_kind IN ('CONTEXT_CONTENT', 'MEMORY_CONTENT')),
    target_run_id varchar(128) COLLATE "C",
    target_scope_id varchar(128) COLLATE "C",
    target_memory_id varchar(128) COLLATE "C",
    reason varchar(500) NOT NULL CONSTRAINT obs_access_audit_reason_len CHECK (length(btrim(reason)) >= 8),
    viewer_org_id bigint NOT NULL DEFAULT 0,
    viewer_dept_id bigint NOT NULL DEFAULT 0,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp()
);

CREATE INDEX obs_access_audit_target_owner_idx
    ON tianji_agent.agent_observability_access_audit (tenant_id, target_owner_issuer, target_owner_type, target_owner_id, created_at DESC);

CREATE INDEX obs_access_audit_viewer_idx
    ON tianji_agent.agent_observability_access_audit (tenant_id, viewer_subject, created_at DESC);

DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'tianji_runtime') THEN
        GRANT SELECT, INSERT ON tianji_agent.agent_observability_access_audit TO tianji_runtime;
        GRANT USAGE, SELECT ON SEQUENCE tianji_agent.agent_observability_access_audit_audit_id_seq TO tianji_runtime;
        REVOKE UPDATE, DELETE, TRUNCATE ON tianji_agent.agent_observability_access_audit FROM tianji_runtime;
    END IF;
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'dw_reader') THEN
        GRANT SELECT ON tianji_agent.agent_observability_access_audit TO dw_reader;
    END IF;
END $$;
