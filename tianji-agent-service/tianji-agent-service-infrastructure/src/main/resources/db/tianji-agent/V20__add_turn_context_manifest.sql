-- Turn-level context manifest and encrypted payload reference for Tianji Agent observability.
CREATE TABLE tianji_agent.agent_turn_context_manifest (
    tenant_id bigint NOT NULL CONSTRAINT turn_ctx_manifest_tenant_positive CHECK (tenant_id > 0),
    owner_issuer char(64) COLLATE "C" NOT NULL CONSTRAINT turn_ctx_manifest_issuer_hash CHECK (owner_issuer ~ '^[0-9a-f]{64}$'),
    owner_type varchar(16) COLLATE "C" NOT NULL CONSTRAINT turn_ctx_manifest_owner_type CHECK (owner_type IN ('USER', 'SERVICE', 'APPLICATION')),
    owner_id varchar(256) COLLATE "C" NOT NULL CONSTRAINT turn_ctx_manifest_owner_id CHECK (owner_id <> '' AND owner_id = btrim(owner_id)),
    chat_id varchar(128) COLLATE "C" NOT NULL,
    run_id varchar(64) COLLATE "C" NOT NULL,
    turn_id varchar(128) COLLATE "C" NOT NULL,
    agent_key varchar(128) COLLATE "C" NOT NULL,
    agent_version bigint NOT NULL CONSTRAINT turn_ctx_manifest_version_positive CHECK (agent_version > 0),
    agent_content_sha256 char(64) COLLATE "C" NOT NULL,
    model_alias varchar(128) COLLATE "C" NOT NULL,
    window_tokens integer NOT NULL CONSTRAINT turn_ctx_manifest_window_positive CHECK (window_tokens > 0),
    output_reserve integer NOT NULL CONSTRAINT turn_ctx_manifest_reserve_nonneg CHECK (output_reserve >= 0),
    estimated_input_tokens integer NOT NULL CONSTRAINT turn_ctx_manifest_est_nonneg CHECK (estimated_input_tokens >= 0),
    actual_input_tokens integer,
    cached_tokens integer,
    output_tokens integer,
    zones jsonb NOT NULL CONSTRAINT turn_ctx_manifest_zones_object CHECK (jsonb_typeof(zones) = 'object'),
    sources jsonb NOT NULL CONSTRAINT turn_ctx_manifest_sources_array CHECK (jsonb_typeof(sources) = 'array'),
    trims jsonb NOT NULL CONSTRAINT turn_ctx_manifest_trims_array CHECK (jsonb_typeof(trims) = 'array'),
    compaction jsonb NOT NULL CONSTRAINT turn_ctx_manifest_compaction_object CHECK (jsonb_typeof(compaction) = 'object'),
    memory jsonb NOT NULL CONSTRAINT turn_ctx_manifest_memory_object CHECK (jsonb_typeof(memory) = 'object'),
    content_ref varchar(512) COLLATE "C",
    content_sha256 char(64) COLLATE "C",
    content_expires_at timestamptz,
    org_id bigint NOT NULL DEFAULT 0,
    dept_id bigint NOT NULL DEFAULT 0,
    create_user_id varchar(128) COLLATE "C" NOT NULL DEFAULT '',
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    CONSTRAINT agent_turn_context_manifest_pkey PRIMARY KEY (tenant_id, run_id)
);

CREATE INDEX turn_ctx_manifest_owner_chat_idx
    ON tianji_agent.agent_turn_context_manifest (tenant_id, owner_issuer, owner_type, owner_id, chat_id, created_at DESC);

CREATE INDEX turn_ctx_manifest_agent_created_idx
    ON tianji_agent.agent_turn_context_manifest (tenant_id, agent_key, created_at DESC);

CREATE INDEX turn_ctx_manifest_content_expiry_idx
    ON tianji_agent.agent_turn_context_manifest (content_expires_at)
    WHERE content_ref IS NOT NULL AND content_expires_at IS NOT NULL;

DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'tianji_runtime') THEN
        GRANT SELECT, INSERT, UPDATE, DELETE ON tianji_agent.agent_turn_context_manifest TO tianji_runtime;
    END IF;
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'dw_reader') THEN
        GRANT SELECT ON tianji_agent.agent_turn_context_manifest TO dw_reader;
    END IF;
END $$;
