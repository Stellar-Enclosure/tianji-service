-- Unified Tianquan RBAC3 DataScope columns for user-visible Agent tables.
ALTER TABLE tianji_agent.agent_definition ADD COLUMN IF NOT EXISTS org_id BIGINT NOT NULL DEFAULT 0;
ALTER TABLE tianji_agent.agent_definition ADD COLUMN IF NOT EXISTS dept_id BIGINT NOT NULL DEFAULT 0;
ALTER TABLE tianji_agent.agent_definition ADD COLUMN IF NOT EXISTS create_user_id VARCHAR(128) COLLATE "C" NOT NULL DEFAULT '';

ALTER TABLE tianji_agent.agent_run ADD COLUMN IF NOT EXISTS org_id BIGINT NOT NULL DEFAULT 0;
ALTER TABLE tianji_agent.agent_run ADD COLUMN IF NOT EXISTS dept_id BIGINT NOT NULL DEFAULT 0;
ALTER TABLE tianji_agent.agent_run ADD COLUMN IF NOT EXISTS create_user_id VARCHAR(128) COLLATE "C" NOT NULL DEFAULT '';

ALTER TABLE tianji_agent.agent_session ADD COLUMN IF NOT EXISTS org_id BIGINT NOT NULL DEFAULT 0;
ALTER TABLE tianji_agent.agent_session ADD COLUMN IF NOT EXISTS dept_id BIGINT NOT NULL DEFAULT 0;
ALTER TABLE tianji_agent.agent_session ADD COLUMN IF NOT EXISTS create_user_id VARCHAR(128) COLLATE "C" NOT NULL DEFAULT '';
