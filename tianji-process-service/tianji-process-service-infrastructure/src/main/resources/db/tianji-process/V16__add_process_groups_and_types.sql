-- Process group, type and definition classification storage. Apply externally in the existing Process Flyway history.
CREATE TABLE tianji_process_group (
    tenant_id bigint NOT NULL,
    group_code varchar(128) COLLATE "C" NOT NULL,
    group_name varchar(128) COLLATE "C" NOT NULL,
    description varchar(256) COLLATE "C",
    sort_order integer NOT NULL,
    enabled boolean NOT NULL,
    last_command_id varchar(128) COLLATE "C" NOT NULL,
    created_at timestamptz(6) NOT NULL,
    updated_at timestamptz(6) NOT NULL,
    CONSTRAINT tianji_process_group_pkey PRIMARY KEY (tenant_id,group_code),
    CONSTRAINT process_group_identity_check CHECK (
        tenant_id>0 AND group_code ~ '^pg-[A-Za-z0-9_.-]{1,125}$'
        AND btrim(group_name)<>'' AND group_name !~ '[[:cntrl:]]'
        AND (description IS NULL OR description !~ '[[:cntrl:]]')
        AND sort_order>=0 AND sort_order<=1000000
        AND last_command_id<>'' AND updated_at>=created_at
    )
);

CREATE TABLE tianji_process_type (
    tenant_id bigint NOT NULL,
    type_code varchar(128) COLLATE "C" NOT NULL,
    group_code varchar(128) COLLATE "C" NOT NULL,
    type_name varchar(128) COLLATE "C" NOT NULL,
    description varchar(256) COLLATE "C",
    sort_order integer NOT NULL,
    enabled boolean NOT NULL,
    last_command_id varchar(128) COLLATE "C" NOT NULL,
    created_at timestamptz(6) NOT NULL,
    updated_at timestamptz(6) NOT NULL,
    CONSTRAINT tianji_process_type_pkey PRIMARY KEY (tenant_id,type_code),
    CONSTRAINT process_type_identity_check CHECK (
        tenant_id>0 AND type_code ~ '^pt-[A-Za-z0-9_.-]{1,125}$'
        AND group_code ~ '^pg-[A-Za-z0-9_.-]{1,125}$'
        AND btrim(type_name)<>'' AND type_name !~ '[[:cntrl:]]'
        AND (description IS NULL OR description !~ '[[:cntrl:]]')
        AND sort_order>=0 AND sort_order<=1000000
        AND last_command_id<>'' AND updated_at>=created_at
    )
);

CREATE TABLE tianji_process_definition_catalog (
    tenant_id bigint NOT NULL,
    definition_key varchar(128) COLLATE "C" NOT NULL,
    group_code varchar(128) COLLATE "C" NOT NULL,
    type_code varchar(128) COLLATE "C" NOT NULL,
    last_command_id varchar(128) COLLATE "C" NOT NULL,
    created_at timestamptz(6) NOT NULL,
    updated_at timestamptz(6) NOT NULL,
    CONSTRAINT tianji_process_definition_catalog_pkey PRIMARY KEY (tenant_id,definition_key),
    CONSTRAINT process_definition_catalog_check CHECK (
        tenant_id>0 AND definition_key ~ '^[A-Za-z_][A-Za-z0-9_.-]{0,127}$'
        AND group_code ~ '^pg-[A-Za-z0-9_.-]{1,125}$'
        AND type_code ~ '^pt-[A-Za-z0-9_.-]{1,125}$'
        AND last_command_id<>'' AND updated_at>=created_at
    )
);

ALTER TABLE tianji_process_group ADD CONSTRAINT process_group_name_uq UNIQUE (tenant_id,group_name);
ALTER TABLE tianji_process_type ADD CONSTRAINT process_type_group_pair_uq UNIQUE (tenant_id,group_code,type_code);
ALTER TABLE tianji_process_type ADD CONSTRAINT process_type_group_name_uq UNIQUE (tenant_id,group_code,type_name);
ALTER TABLE tianji_process_type ADD CONSTRAINT process_type_group_fk FOREIGN KEY (tenant_id,group_code) REFERENCES tianji_process_group (tenant_id,group_code) ON DELETE NO ACTION;
ALTER TABLE tianji_process_definition_catalog ADD CONSTRAINT process_definition_type_fk FOREIGN KEY (tenant_id,group_code,type_code) REFERENCES tianji_process_type (tenant_id,group_code,type_code) ON DELETE NO ACTION;
CREATE INDEX process_group_sort_idx ON tianji_process_group (tenant_id,sort_order,created_at,group_code);
CREATE INDEX process_type_group_sort_idx ON tianji_process_type (tenant_id,group_code,sort_order,created_at,type_code);
CREATE INDEX process_definition_group_type_idx ON tianji_process_definition_catalog (tenant_id,group_code,type_code,definition_key);
