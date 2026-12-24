-- Unified Tianquan RBAC3 DataScope columns for user-visible Process tables.
ALTER TABLE tianji_process_release ADD COLUMN IF NOT EXISTS org_id BIGINT NOT NULL DEFAULT 0;
ALTER TABLE tianji_process_release ADD COLUMN IF NOT EXISTS dept_id BIGINT NOT NULL DEFAULT 0;
ALTER TABLE tianji_process_release ADD COLUMN IF NOT EXISTS create_user_id VARCHAR(128) COLLATE "C" NOT NULL DEFAULT '';

ALTER TABLE tianji_process_draft ADD COLUMN IF NOT EXISTS org_id BIGINT NOT NULL DEFAULT 0;
ALTER TABLE tianji_process_draft ADD COLUMN IF NOT EXISTS dept_id BIGINT NOT NULL DEFAULT 0;
ALTER TABLE tianji_process_draft ADD COLUMN IF NOT EXISTS create_user_id VARCHAR(128) COLLATE "C" NOT NULL DEFAULT '';

ALTER TABLE tianji_process_automation_release ADD COLUMN IF NOT EXISTS org_id BIGINT NOT NULL DEFAULT 0;
ALTER TABLE tianji_process_automation_release ADD COLUMN IF NOT EXISTS dept_id BIGINT NOT NULL DEFAULT 0;
ALTER TABLE tianji_process_automation_release ADD COLUMN IF NOT EXISTS create_user_id VARCHAR(128) COLLATE "C" NOT NULL DEFAULT '';

ALTER TABLE tianji_process_instance_binding ADD COLUMN IF NOT EXISTS org_id BIGINT NOT NULL DEFAULT 0;
ALTER TABLE tianji_process_instance_binding ADD COLUMN IF NOT EXISTS dept_id BIGINT NOT NULL DEFAULT 0;
ALTER TABLE tianji_process_instance_binding ADD COLUMN IF NOT EXISTS create_user_id VARCHAR(128) COLLATE "C" NOT NULL DEFAULT '';

ALTER TABLE tianji_governed_process_start ADD COLUMN IF NOT EXISTS org_id BIGINT NOT NULL DEFAULT 0;
ALTER TABLE tianji_governed_process_start ADD COLUMN IF NOT EXISTS dept_id BIGINT NOT NULL DEFAULT 0;
ALTER TABLE tianji_governed_process_start ADD COLUMN IF NOT EXISTS create_user_id VARCHAR(128) COLLATE "C" NOT NULL DEFAULT '';

ALTER TABLE tianji_case_start_provenance ADD COLUMN IF NOT EXISTS org_id BIGINT NOT NULL DEFAULT 0;
ALTER TABLE tianji_case_start_provenance ADD COLUMN IF NOT EXISTS dept_id BIGINT NOT NULL DEFAULT 0;
ALTER TABLE tianji_case_start_provenance ADD COLUMN IF NOT EXISTS create_user_id VARCHAR(128) COLLATE "C" NOT NULL DEFAULT '';

ALTER TABLE tianji_process_group ADD COLUMN IF NOT EXISTS org_id BIGINT NOT NULL DEFAULT 0;
ALTER TABLE tianji_process_group ADD COLUMN IF NOT EXISTS dept_id BIGINT NOT NULL DEFAULT 0;
ALTER TABLE tianji_process_group ADD COLUMN IF NOT EXISTS create_user_id VARCHAR(128) COLLATE "C" NOT NULL DEFAULT '';

ALTER TABLE tianji_process_type ADD COLUMN IF NOT EXISTS org_id BIGINT NOT NULL DEFAULT 0;
ALTER TABLE tianji_process_type ADD COLUMN IF NOT EXISTS dept_id BIGINT NOT NULL DEFAULT 0;
ALTER TABLE tianji_process_type ADD COLUMN IF NOT EXISTS create_user_id VARCHAR(128) COLLATE "C" NOT NULL DEFAULT '';

ALTER TABLE tianji_process_definition_catalog ADD COLUMN IF NOT EXISTS org_id BIGINT NOT NULL DEFAULT 0;
ALTER TABLE tianji_process_definition_catalog ADD COLUMN IF NOT EXISTS dept_id BIGINT NOT NULL DEFAULT 0;
ALTER TABLE tianji_process_definition_catalog ADD COLUMN IF NOT EXISTS create_user_id VARCHAR(128) COLLATE "C" NOT NULL DEFAULT '';
