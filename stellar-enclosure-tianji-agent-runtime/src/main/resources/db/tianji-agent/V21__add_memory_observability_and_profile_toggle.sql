-- Phase 3: Live 1024-dim bge-m3 memory vector index, per-user cross-Agent profile toggle,
-- and memory recall/write/gate observability access log.
-- Preserves V10 base memory fact tables untouched for MemoryStorageVerifier & MemoryMigrationIT.

CREATE TABLE tianji_agent.agent_live_memory_embedding (
    tenant_id bigint NOT NULL CONSTRAINT live_mem_emb_tenant_positive CHECK (tenant_id > 0),
    owner_issuer char(64) COLLATE "C" NOT NULL CONSTRAINT live_mem_emb_issuer_hash CHECK (owner_issuer ~ '^[0-9a-f]{64}$'),
    owner_type varchar(16) COLLATE "C" NOT NULL CONSTRAINT live_mem_emb_owner_type CHECK (owner_type IN ('USER', 'TEAM', 'SERVICE', 'APPLICATION')),
    owner_id varchar(256) COLLATE "C" NOT NULL CONSTRAINT live_mem_emb_owner_id CHECK (length(owner_id) > 0),
    scope_id varchar(128) COLLATE "C" NOT NULL CONSTRAINT live_mem_emb_scope_id CHECK (length(scope_id) > 0),
    memory_id varchar(128) COLLATE "C" NOT NULL CONSTRAINT live_mem_emb_memory_id CHECK (length(memory_id) > 0),
    content_revision bigint NOT NULL CONSTRAINT live_mem_emb_revision_pos CHECK (content_revision > 0),
    model_ref varchar(128) COLLATE "C" NOT NULL,
    content_sha256 char(64) COLLATE "C" NOT NULL CONSTRAINT live_mem_emb_sha256 CHECK (content_sha256 ~ '^[0-9a-f]{64}$'),
    embedding public.vector(1024) NOT NULL,
    updated_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    CONSTRAINT agent_live_memory_embedding_pkey
        PRIMARY KEY (tenant_id, owner_issuer, owner_type, owner_id, scope_id, memory_id),
    CONSTRAINT agent_live_memory_embedding_entry_fk
        FOREIGN KEY (tenant_id, owner_issuer, owner_type, owner_id, scope_id, memory_id)
        REFERENCES tianji_agent.agent_memory_entry (tenant_id, owner_issuer, owner_type, owner_id, scope_id, memory_id)
        ON DELETE CASCADE
);

CREATE INDEX agent_live_memory_embedding_hnsw_idx
    ON tianji_agent.agent_live_memory_embedding USING hnsw (embedding public.vector_cosine_ops);

CREATE TABLE tianji_agent.agent_memory_user_preference (
    tenant_id bigint NOT NULL CONSTRAINT mem_user_pref_tenant_positive CHECK (tenant_id > 0),
    owner_issuer char(64) COLLATE "C" NOT NULL CONSTRAINT mem_user_pref_issuer_hash CHECK (owner_issuer ~ '^[0-9a-f]{64}$'),
    owner_type varchar(16) COLLATE "C" NOT NULL CONSTRAINT mem_user_pref_owner_type CHECK (owner_type IN ('USER', 'TEAM', 'SERVICE', 'APPLICATION')),
    owner_id varchar(256) COLLATE "C" NOT NULL CONSTRAINT mem_user_pref_owner_id CHECK (length(owner_id) > 0),
    profile_enabled boolean NOT NULL DEFAULT TRUE,
    updated_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    CONSTRAINT agent_memory_user_preference_pkey
        PRIMARY KEY (tenant_id, owner_issuer, owner_type, owner_id)
);

CREATE TABLE tianji_agent.agent_memory_access_log (
    log_id bigserial PRIMARY KEY,
    tenant_id bigint NOT NULL CONSTRAINT mem_access_log_tenant_positive CHECK (tenant_id > 0),
    owner_issuer char(64) COLLATE "C" NOT NULL CONSTRAINT mem_access_log_issuer_hash CHECK (owner_issuer ~ '^[0-9a-f]{64}$'),
    owner_type varchar(16) COLLATE "C" NOT NULL CONSTRAINT mem_access_log_owner_type CHECK (owner_type IN ('USER', 'TEAM', 'SERVICE', 'APPLICATION')),
    owner_id varchar(256) COLLATE "C" NOT NULL CONSTRAINT mem_access_log_owner_id CHECK (length(owner_id) > 0),
    scope_id varchar(128) COLLATE "C" NOT NULL CONSTRAINT mem_access_log_scope_id CHECK (length(scope_id) > 0),
    memory_id varchar(128) COLLATE "C",
    memory_revision bigint,
    agent_key varchar(128) COLLATE "C" NOT NULL DEFAULT '',
    chat_id varchar(128) COLLATE "C",
    run_id varchar(128) COLLATE "C",
    action varchar(32) COLLATE "C" NOT NULL CONSTRAINT mem_access_log_action CHECK (
        action IN (
            'RECALL',
            'INJECT',
            'OVERRIDDEN_BY_AGENT',
            'AUTO_CREATE',
            'CORRECT',
            'FORGET',
            'EXPIRE',
            'DROP_GATE',
            'DOWNGRADE_TO_AGENT',
            'USER_UNDO',
            'PROFILE_TOGGLE'
        )
    ),
    reason_code varchar(64) COLLATE "C",
    score double precision,
    confidence double precision,
    details jsonb NOT NULL DEFAULT '{}'::jsonb CONSTRAINT mem_access_log_details_obj CHECK (jsonb_typeof(details) = 'object'),
    org_id bigint NOT NULL DEFAULT 0,
    dept_id bigint NOT NULL DEFAULT 0,
    create_user_id varchar(128) COLLATE "C" NOT NULL DEFAULT '',
    created_at timestamptz NOT NULL DEFAULT clock_timestamp()
);

CREATE INDEX mem_access_log_owner_created_idx
    ON tianji_agent.agent_memory_access_log (tenant_id, owner_issuer, owner_type, owner_id, created_at DESC);

CREATE INDEX mem_access_log_run_idx
    ON tianji_agent.agent_memory_access_log (tenant_id, run_id)
    WHERE run_id IS NOT NULL;

CREATE INDEX mem_access_log_agent_created_idx
    ON tianji_agent.agent_memory_access_log (tenant_id, agent_key, created_at DESC);

CREATE INDEX mem_access_log_entry_created_idx
    ON tianji_agent.agent_memory_access_log (tenant_id, owner_issuer, owner_type, owner_id, scope_id, memory_id, created_at DESC)
    WHERE memory_id IS NOT NULL;

DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'tianji_runtime') THEN
        GRANT SELECT, INSERT, UPDATE, DELETE ON tianji_agent.agent_live_memory_embedding TO tianji_runtime;
        GRANT SELECT, INSERT, UPDATE, DELETE ON tianji_agent.agent_memory_user_preference TO tianji_runtime;
        GRANT SELECT, INSERT, UPDATE, DELETE ON tianji_agent.agent_memory_access_log TO tianji_runtime;
        GRANT USAGE, SELECT ON SEQUENCE tianji_agent.agent_memory_access_log_log_id_seq TO tianji_runtime;
    END IF;
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'dw_reader') THEN
        GRANT SELECT ON tianji_agent.agent_live_memory_embedding TO dw_reader;
        GRANT SELECT ON tianji_agent.agent_memory_user_preference TO dw_reader;
        GRANT SELECT ON tianji_agent.agent_memory_access_log TO dw_reader;
    END IF;
END $$;
