package top.egon.cola.platform.tianji.process.infrastructure.release.taxonomy;

import jakarta.validation.constraints.NotNull;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.validation.annotation.Validated;
import top.egon.cola.platform.tianji.contract.orchestration.automation.taxonomy.ProcessDefinitionClassificationDTO;
import top.egon.cola.platform.tianji.contract.orchestration.automation.taxonomy.ProcessGroupDTO;
import top.egon.cola.platform.tianji.contract.orchestration.automation.taxonomy.ProcessTaxonomyTreeDTO;
import top.egon.cola.platform.tianji.contract.orchestration.automation.taxonomy.ProcessTypeDTO;
import top.egon.cola.platform.tianji.process.common.error.ProcessConflictException;
import top.egon.cola.platform.tianji.process.common.error.ProcessResourceNotFoundException;
import top.egon.cola.platform.tianquan.auth.starter.datascope.TianquanDataScopeContext;
import top.egon.cola.platform.tianquan.auth.starter.datascope.TianquanDataScopeSqlHelper;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/** Tenant-scoped persistent catalog of process groups, types, and definition classifications. */
@Slf4j
@Validated
public class ProcessTaxonomyStore {
    public static final String DEFAULT_GROUP_CODE = "pg-default";
    public static final String DEFAULT_GROUP_NAME = "默认分组";
    public static final String DEFAULT_TYPE_CODE = "pt-uncategorized";
    public static final String DEFAULT_TYPE_NAME = "未分类";
    private static final String BUILTIN_COMMAND = "builtin-default";

    private final JdbcTemplate jdbc;
    private final String groupsTable;
    private final String typesTable;
    private final String catalogTable;
    private final String draftsTable;
    private final String releasesTable;

    public ProcessTaxonomyStore(JdbcTemplate jdbc, String schema) {
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
        if (schema == null || !schema.matches("[a-z_][a-z0-9_]{0,62}")) {
            throw new IllegalArgumentException("Invalid Process schema");
        }
        this.groupsTable = schema + ".tianji_process_group";
        this.typesTable = schema + ".tianji_process_type";
        this.catalogTable = schema + ".tianji_process_definition_catalog";
        this.draftsTable = schema + ".tianji_process_draft";
        this.releasesTable = schema + ".tianji_process_automation_release";
    }

    public Instant now() {
        return Objects.requireNonNull(
                jdbc.queryForObject("SELECT pg_catalog.clock_timestamp()::timestamptz(6)", OffsetDateTime.class))
                .toInstant();
    }

    public void ensureDefaultTaxonomy(long tenantId, @NotNull Instant now) {
        OffsetDateTime ts = stamp(now);
        jdbc.update("""
                INSERT INTO %s (tenant_id,group_code,group_name,description,sort_order,enabled,last_command_id,created_at,updated_at)
                VALUES (?,?,?,NULL,0,true,?,?,?)
                ON CONFLICT (tenant_id,group_code) DO NOTHING
                """.formatted(groupsTable), tenantId, DEFAULT_GROUP_CODE, DEFAULT_GROUP_NAME, BUILTIN_COMMAND, ts, ts);
        jdbc.update("""
                INSERT INTO %s (tenant_id,type_code,group_code,type_name,description,sort_order,enabled,last_command_id,created_at,updated_at)
                VALUES (?,?,?,?,NULL,0,true,?,?,?)
                ON CONFLICT (tenant_id,type_code) DO NOTHING
                """.formatted(typesTable), tenantId, DEFAULT_TYPE_CODE, DEFAULT_GROUP_CODE, DEFAULT_TYPE_NAME, BUILTIN_COMMAND, ts, ts);
    }

    public ProcessTaxonomyTreeDTO readTree(long tenantId) {
        Instant observedAt = now();
        var groupSql = new StringBuilder(
                "SELECT group_code,group_name,description,sort_order,enabled,last_command_id,created_at,updated_at FROM ")
                .append(groupsTable).append(" WHERE tenant_id=?");
        var groupParams = new ArrayList<Object>(List.of(tenantId));
        TianquanDataScopeSqlHelper.appendReadPredicate(groupSql, groupParams, TianquanDataScopeSqlHelper.SqlColumns.standard(""));
        groupSql.append(" ORDER BY sort_order ASC,created_at ASC,group_code ASC");
        List<GroupRow> groupRows = jdbc.query(groupSql.toString(), (rs, index) -> readGroup(rs), groupParams.toArray());

        var typeSql = new StringBuilder(
                "SELECT type_code,group_code,type_name,description,sort_order,enabled,last_command_id,created_at,updated_at FROM ")
                .append(typesTable).append(" WHERE tenant_id=?");
        var typeParams = new ArrayList<Object>(List.of(tenantId));
        TianquanDataScopeSqlHelper.appendReadPredicate(typeSql, typeParams, TianquanDataScopeSqlHelper.SqlColumns.standard(""));
        typeSql.append(" ORDER BY sort_order ASC,created_at ASC,type_code ASC");
        List<TypeRow> typeRows = jdbc.query(typeSql.toString(), (rs, index) -> readType(rs), typeParams.toArray());

        Map<String, GroupRow> groupsByCode = new LinkedHashMap<>();
        boolean hasDefaultGroup = groupRows.stream().anyMatch(g -> DEFAULT_GROUP_CODE.equals(g.groupCode()));
        if (!hasDefaultGroup) {
            groupsByCode.put(DEFAULT_GROUP_CODE, new GroupRow(
                    DEFAULT_GROUP_CODE, DEFAULT_GROUP_NAME, null, 0, true, BUILTIN_COMMAND, observedAt, observedAt));
        }
        for (GroupRow row : groupRows) {
            groupsByCode.put(row.groupCode(), row);
        }

        Map<String, List<TypeRow>> typesByGroup = new LinkedHashMap<>();
        groupsByCode.keySet().forEach(code -> typesByGroup.put(code, new ArrayList<>()));
        boolean hasDefaultType = typeRows.stream().anyMatch(t -> DEFAULT_TYPE_CODE.equals(t.typeCode()));
        if (!hasDefaultType) {
            typesByGroup.get(DEFAULT_GROUP_CODE).add(new TypeRow(
                    DEFAULT_TYPE_CODE, DEFAULT_GROUP_CODE, DEFAULT_TYPE_NAME, null, 0, true, BUILTIN_COMMAND, observedAt, observedAt));
        }
        Map<String, TypeRow> typesByCode = new LinkedHashMap<>();
        if (!hasDefaultType) {
            typesByCode.put(DEFAULT_TYPE_CODE, typesByGroup.get(DEFAULT_GROUP_CODE).getFirst());
        }
        for (TypeRow row : typeRows) {
            typesByGroup.computeIfAbsent(row.groupCode(), ignored -> new ArrayList<>()).add(row);
            typesByCode.put(row.typeCode(), row);
        }

        var catalogSql = new StringBuilder(
                "SELECT definition_key,group_code,type_code,last_command_id,created_at,updated_at FROM ")
                .append(catalogTable).append(" WHERE tenant_id=?");
        var catalogParams = new ArrayList<Object>(List.of(tenantId));
        TianquanDataScopeSqlHelper.appendReadPredicate(catalogSql, catalogParams, TianquanDataScopeSqlHelper.SqlColumns.standard(""));
        catalogSql.append(" ORDER BY definition_key ASC");
        List<CatalogRow> explicitRows = jdbc.query(catalogSql.toString(), (rs, index) -> readCatalog(rs), catalogParams.toArray());
        Set<String> knownDefinitions = new LinkedHashSet<>();
        List<ProcessDefinitionClassificationDTO> definitions = new ArrayList<>();
        Map<String, Integer> countByType = new LinkedHashMap<>();

        for (CatalogRow row : explicitRows) {
            GroupRow group = groupsByCode.get(row.groupCode());
            TypeRow type = typesByCode.get(row.typeCode());
            if (group == null || type == null) continue;
            knownDefinitions.add(row.definitionKey());
            countByType.merge(type.typeCode(), 1, Integer::sum);
            definitions.add(ProcessDefinitionClassificationDTO.builder()
                    .definitionKey(row.definitionKey())
                    .groupCode(group.groupCode())
                    .groupName(group.name())
                    .typeCode(type.typeCode())
                    .typeName(type.name())
                    .builtInFallback(false)
                    .updatedAt(row.updatedAt())
                    .build());
        }

        var legacySql = new StringBuilder("SELECT definition_key, MAX(updated_at) AS latest_at FROM (")
                .append("SELECT definition_key, updated_at FROM ").append(draftsTable)
                .append(" WHERE tenant_id=? AND state<>'DISCARDED'");
        var legacyParams = new ArrayList<Object>();
        legacyParams.add(tenantId);
        TianquanDataScopeSqlHelper.appendReadPredicate(legacySql, legacyParams, TianquanDataScopeSqlHelper.SqlColumns.standard(""));
        legacySql.append(" UNION ALL SELECT root_definition_key AS definition_key, created_at::timestamptz(6) AS updated_at FROM ")
                .append(releasesTable).append(" WHERE tenant_id=?");
        legacyParams.add(tenantId);
        TianquanDataScopeSqlHelper.appendReadPredicate(legacySql, legacyParams, TianquanDataScopeSqlHelper.SqlColumns.standard(""));
        legacySql.append(") observed GROUP BY definition_key ORDER BY definition_key ASC");
        List<LegacyDefinitionRow> legacyDefinitions = jdbc.query(legacySql.toString(),
                (rs, index) -> new LegacyDefinitionRow(rs.getString("definition_key"), instant(rs, "latest_at")),
                legacyParams.toArray());

        GroupRow defaultGroup = groupsByCode.get(DEFAULT_GROUP_CODE);
        TypeRow defaultType = typesByCode.get(DEFAULT_TYPE_CODE);
        for (LegacyDefinitionRow legacy : legacyDefinitions) {
            if (knownDefinitions.add(legacy.definitionKey())) {
                countByType.merge(DEFAULT_TYPE_CODE, 1, Integer::sum);
                definitions.add(ProcessDefinitionClassificationDTO.builder()
                        .definitionKey(legacy.definitionKey())
                        .groupCode(DEFAULT_GROUP_CODE)
                        .groupName(defaultGroup.name())
                        .typeCode(DEFAULT_TYPE_CODE)
                        .typeName(defaultType.name())
                        .builtInFallback(true)
                        .updatedAt(legacy.latestAt())
                        .build());
            }
        }

        List<ProcessGroupDTO> groups = new ArrayList<>();
        for (GroupRow group : groupsByCode.values()) {
            List<ProcessTypeDTO> types = new ArrayList<>();
            int groupTotal = 0;
            for (TypeRow type : typesByGroup.getOrDefault(group.groupCode(), List.of())) {
                int count = countByType.getOrDefault(type.typeCode(), 0);
                groupTotal += count;
                types.add(toTypeDto(type, count));
            }
            groups.add(toGroupDto(group, groupTotal, types));
        }
        return ProcessTaxonomyTreeDTO.builder()
                .observedAt(observedAt)
                .groups(groups)
                .definitions(definitions)
                .build();
    }

    public Optional<GroupRow> findGroupByCommand(long tenantId, String commandId) {
        var sql = new StringBuilder(
                "SELECT group_code,group_name,description,sort_order,enabled,last_command_id,created_at,updated_at FROM ")
                .append(groupsTable).append(" WHERE tenant_id=? AND last_command_id=?");
        var params = new ArrayList<Object>(List.of(tenantId, commandId));
        TianquanDataScopeSqlHelper.appendReadPredicate(sql, params, TianquanDataScopeSqlHelper.SqlColumns.standard(""));
        return jdbc.query(sql.toString(), (rs, index) -> readGroup(rs), params.toArray()).stream().findFirst();
    }

    public Optional<GroupRow> findGroup(long tenantId, String groupCode) {
        var sql = new StringBuilder(
                "SELECT group_code,group_name,description,sort_order,enabled,last_command_id,created_at,updated_at FROM ")
                .append(groupsTable).append(" WHERE tenant_id=? AND group_code=?");
        var params = new ArrayList<Object>(List.of(tenantId, groupCode));
        if (!DEFAULT_GROUP_CODE.equals(groupCode)) {
            TianquanDataScopeSqlHelper.appendReadPredicate(sql, params, TianquanDataScopeSqlHelper.SqlColumns.standard(""));
        }
        sql.append(" FOR UPDATE");
        return jdbc.query(sql.toString(), (rs, index) -> readGroup(rs), params.toArray()).stream().findFirst();
    }

    public Optional<TypeRow> findTypeByCommand(long tenantId, String commandId) {
        var sql = new StringBuilder(
                "SELECT type_code,group_code,type_name,description,sort_order,enabled,last_command_id,created_at,updated_at FROM ")
                .append(typesTable).append(" WHERE tenant_id=? AND last_command_id=?");
        var params = new ArrayList<Object>(List.of(tenantId, commandId));
        TianquanDataScopeSqlHelper.appendReadPredicate(sql, params, TianquanDataScopeSqlHelper.SqlColumns.standard(""));
        return jdbc.query(sql.toString(), (rs, index) -> readType(rs), params.toArray()).stream().findFirst();
    }

    public Optional<TypeRow> findType(long tenantId, String groupCode, String typeCode) {
        var sql = new StringBuilder(
                "SELECT type_code,group_code,type_name,description,sort_order,enabled,last_command_id,created_at,updated_at FROM ")
                .append(typesTable).append(" WHERE tenant_id=? AND group_code=? AND type_code=?");
        var params = new ArrayList<Object>(List.of(tenantId, groupCode, typeCode));
        if (!DEFAULT_TYPE_CODE.equals(typeCode)) {
            TianquanDataScopeSqlHelper.appendReadPredicate(sql, params, TianquanDataScopeSqlHelper.SqlColumns.standard(""));
        }
        sql.append(" FOR UPDATE");
        return jdbc.query(sql.toString(), (rs, index) -> readType(rs), params.toArray()).stream().findFirst();
    }

    public int nextGroupSortOrder(long tenantId) {
        Integer max = jdbc.queryForObject(
                "SELECT COALESCE(MAX(sort_order), 0) FROM " + groupsTable + " WHERE tenant_id=?",
                Integer.class, tenantId);
        return Math.min(1_000_000, (max == null ? 0 : max) + 10);
    }

    public int nextTypeSortOrder(long tenantId, String groupCode) {
        Integer max = jdbc.queryForObject(
                "SELECT COALESCE(MAX(sort_order), 0) FROM " + typesTable + " WHERE tenant_id=? AND group_code=?",
                Integer.class, tenantId, groupCode);
        return Math.min(1_000_000, (max == null ? 0 : max) + 10);
    }

    public GroupRow insertGroup(long tenantId, String groupCode, String name, String description,
                                int sortOrder, String commandId, Instant now) {
        OffsetDateTime ts = stamp(now);
        try {
            int written = jdbc.update("""
                    INSERT INTO %s (tenant_id,group_code,group_name,description,sort_order,enabled,last_command_id,org_id,dept_id,create_user_id,created_at,updated_at)
                    VALUES (?,?,?,?,?,true,?,?,?,?,?,?)
                    """.formatted(groupsTable), tenantId, groupCode, name, description, sortOrder, commandId,
                    TianquanDataScopeContext.currentOrgId(), TianquanDataScopeContext.currentDeptId(),
                    TianquanDataScopeSqlHelper.currentCreateUserId(""), ts, ts);
            if (written != 1) throw new IllegalStateException("Process group insert did not write one row");
        } catch (DuplicateKeyException duplicate) {
            throw new ProcessConflictException();
        }
        return new GroupRow(groupCode, name, description, sortOrder, true, commandId, now, now);
    }

    public GroupRow updateGroup(long tenantId, String groupCode, String name, String description,
                                boolean enabled, String commandId, Instant now) {
        assertWriteAllowed("SELECT org_id,dept_id,create_user_id FROM " + groupsTable + " WHERE tenant_id=? AND group_code=?",
                tenantId, groupCode);
        try {
            int written = jdbc.update("""
                    UPDATE %s SET group_name=?,description=?,enabled=?,last_command_id=?,updated_at=?
                    WHERE tenant_id=? AND group_code=?
                    """.formatted(groupsTable), name, description, enabled, commandId, stamp(now), tenantId, groupCode);
            if (written != 1) throw new ProcessResourceNotFoundException();
        } catch (DuplicateKeyException duplicate) {
            throw new ProcessConflictException();
        }
        return findGroup(tenantId, groupCode).orElseThrow(ProcessResourceNotFoundException::new);
    }

    public TypeRow insertType(long tenantId, String typeCode, String groupCode, String name, String description,
                              int sortOrder, String commandId, Instant now) {
        OffsetDateTime ts = stamp(now);
        try {
            int written = jdbc.update("""
                    INSERT INTO %s (tenant_id,type_code,group_code,type_name,description,sort_order,enabled,last_command_id,org_id,dept_id,create_user_id,created_at,updated_at)
                    VALUES (?,?,?,?,?,?,true,?,?,?,?,?,?)
                    """.formatted(typesTable), tenantId, typeCode, groupCode, name, description, sortOrder, commandId,
                    TianquanDataScopeContext.currentOrgId(), TianquanDataScopeContext.currentDeptId(),
                    TianquanDataScopeSqlHelper.currentCreateUserId(""), ts, ts);
            if (written != 1) throw new IllegalStateException("Process type insert did not write one row");
        } catch (DuplicateKeyException duplicate) {
            throw new ProcessConflictException();
        }
        return new TypeRow(typeCode, groupCode, name, description, sortOrder, true, commandId, now, now);
    }

    public TypeRow updateType(long tenantId, String groupCode, String typeCode, String name, String description,
                              boolean enabled, String commandId, Instant now) {
        assertWriteAllowed("SELECT org_id,dept_id,create_user_id FROM " + typesTable + " WHERE tenant_id=? AND group_code=? AND type_code=?",
                tenantId, groupCode, typeCode);
        try {
            int written = jdbc.update("""
                    UPDATE %s SET type_name=?,description=?,enabled=?,last_command_id=?,updated_at=?
                    WHERE tenant_id=? AND group_code=? AND type_code=?
                    """.formatted(typesTable), name, description, enabled, commandId, stamp(now), tenantId, groupCode, typeCode);
            if (written != 1) throw new ProcessResourceNotFoundException();
        } catch (DuplicateKeyException duplicate) {
            throw new ProcessConflictException();
        }
        return findType(tenantId, groupCode, typeCode).orElseThrow(ProcessResourceNotFoundException::new);
    }

    public ProcessDefinitionClassificationDTO getClassification(long tenantId, String definitionKey) {
        var sql = new StringBuilder("""
                SELECT c.definition_key,c.group_code,g.group_name,c.type_code,t.type_name,c.updated_at
                FROM %s c
                JOIN %s g ON g.tenant_id=c.tenant_id AND g.group_code=c.group_code
                JOIN %s t ON t.tenant_id=c.tenant_id AND t.group_code=c.group_code AND t.type_code=c.type_code
                WHERE c.tenant_id=? AND c.definition_key=?
                """.formatted(catalogTable, groupsTable, typesTable));
        var params = new ArrayList<Object>(List.of(tenantId, definitionKey));
        TianquanDataScopeSqlHelper.appendReadPredicate(sql, params, TianquanDataScopeSqlHelper.SqlColumns.standard("c"));
        List<ProcessDefinitionClassificationDTO> found = jdbc.query(sql.toString(),
                (rs, index) -> ProcessDefinitionClassificationDTO.builder()
                        .definitionKey(rs.getString("definition_key"))
                        .groupCode(rs.getString("group_code"))
                        .groupName(rs.getString("group_name"))
                        .typeCode(rs.getString("type_code"))
                        .typeName(rs.getString("type_name"))
                        .builtInFallback(false)
                        .updatedAt(instant(rs, "updated_at"))
                        .build(),
                params.toArray());
        if (!found.isEmpty()) return found.getFirst();

        String defaultGroupName = jdbc.query(
                "SELECT group_name FROM " + groupsTable + " WHERE tenant_id=? AND group_code=?",
                (rs, index) -> rs.getString("group_name"), tenantId, DEFAULT_GROUP_CODE)
                .stream().findFirst().orElse(DEFAULT_GROUP_NAME);
        String defaultTypeName = jdbc.query(
                "SELECT type_name FROM " + typesTable + " WHERE tenant_id=? AND type_code=?",
                (rs, index) -> rs.getString("type_name"), tenantId, DEFAULT_TYPE_CODE)
                .stream().findFirst().orElse(DEFAULT_TYPE_NAME);
        return ProcessDefinitionClassificationDTO.builder()
                .definitionKey(definitionKey)
                .groupCode(DEFAULT_GROUP_CODE)
                .groupName(defaultGroupName)
                .typeCode(DEFAULT_TYPE_CODE)
                .typeName(defaultTypeName)
                .builtInFallback(true)
                .updatedAt(now())
                .build();
    }

    public ProcessDefinitionClassificationDTO upsertClassification(long tenantId, String definitionKey,
                                                                   String groupCode, String typeCode,
                                                                   String commandId, Instant now) {
        GroupRow group = findGroup(tenantId, groupCode).orElseThrow(ProcessResourceNotFoundException::new);
        TypeRow type = findType(tenantId, groupCode, typeCode).orElseThrow(ProcessResourceNotFoundException::new);
        Optional<CatalogRow> existing = jdbc.query(
                "SELECT definition_key,group_code,type_code,last_command_id,created_at,updated_at FROM "
                        + catalogTable + " WHERE tenant_id=? AND definition_key=? FOR UPDATE",
                (rs, index) -> readCatalog(rs), tenantId, definitionKey).stream().findFirst();
        if (existing.isPresent() && commandId.equals(existing.get().lastCommandId())) {
            CatalogRow prior = existing.get();
            if (!groupCode.equals(prior.groupCode()) || !typeCode.equals(prior.typeCode())) {
                throw new ProcessConflictException();
            }
            return ProcessDefinitionClassificationDTO.builder()
                    .definitionKey(definitionKey)
                    .groupCode(group.groupCode())
                    .groupName(group.name())
                    .typeCode(type.typeCode())
                    .typeName(type.name())
                    .builtInFallback(false)
                    .updatedAt(prior.updatedAt())
                    .build();
        }
        if (!group.enabled() || !type.enabled()) {
            throw new ProcessConflictException();
        }
        if (existing.isPresent()) {
            assertWriteAllowed("SELECT org_id,dept_id,create_user_id FROM " + catalogTable + " WHERE tenant_id=? AND definition_key=?",
                    tenantId, definitionKey);
        }
        OffsetDateTime ts = stamp(now);
        jdbc.update("""
                INSERT INTO %s (tenant_id,definition_key,group_code,type_code,last_command_id,org_id,dept_id,create_user_id,created_at,updated_at)
                VALUES (?,?,?,?,?,?,?,?,?,?)
                ON CONFLICT (tenant_id,definition_key) DO UPDATE
                SET group_code=EXCLUDED.group_code,type_code=EXCLUDED.type_code,
                    last_command_id=EXCLUDED.last_command_id,updated_at=EXCLUDED.updated_at
                """.formatted(catalogTable), tenantId, definitionKey, groupCode, typeCode, commandId,
                TianquanDataScopeContext.currentOrgId(), TianquanDataScopeContext.currentDeptId(),
                TianquanDataScopeSqlHelper.currentCreateUserId(""), ts, ts);
        return ProcessDefinitionClassificationDTO.builder()
                .definitionKey(definitionKey)
                .groupCode(group.groupCode())
                .groupName(group.name())
                .typeCode(type.typeCode())
                .typeName(type.name())
                .builtInFallback(false)
                .updatedAt(now)
                .build();
    }

    public ProcessGroupDTO groupProjection(long tenantId, GroupRow group) {
        ProcessTaxonomyTreeDTO tree = readTree(tenantId);
        return tree.getGroups().stream()
                .filter(item -> group.groupCode().equals(item.getGroupCode()))
                .findFirst()
                .orElseGet(() -> toGroupDto(group, 0, List.of()));
    }

    public ProcessTypeDTO typeProjection(long tenantId, TypeRow type) {
        ProcessTaxonomyTreeDTO tree = readTree(tenantId);
        return tree.getGroups().stream()
                .filter(group -> type.groupCode().equals(group.getGroupCode()))
                .flatMap(group -> group.getTypes().stream())
                .filter(item -> type.typeCode().equals(item.getTypeCode()))
                .findFirst()
                .orElseGet(() -> toTypeDto(type, 0));
    }

    private static ProcessGroupDTO toGroupDto(GroupRow row, int count, List<ProcessTypeDTO> types) {
        return ProcessGroupDTO.builder()
                .groupCode(row.groupCode())
                .name(row.name())
                .description(row.description())
                .builtIn(DEFAULT_GROUP_CODE.equals(row.groupCode()))
                .enabled(row.enabled())
                .definitionCount(count)
                .createdAt(row.createdAt())
                .updatedAt(row.updatedAt())
                .types(List.copyOf(types))
                .build();
    }

    private static ProcessTypeDTO toTypeDto(TypeRow row, int count) {
        return ProcessTypeDTO.builder()
                .typeCode(row.typeCode())
                .groupCode(row.groupCode())
                .name(row.name())
                .description(row.description())
                .builtIn(DEFAULT_TYPE_CODE.equals(row.typeCode()))
                .enabled(row.enabled())
                .definitionCount(count)
                .createdAt(row.createdAt())
                .updatedAt(row.updatedAt())
                .build();
    }

    private static GroupRow readGroup(ResultSet rs) throws SQLException {
        return new GroupRow(
                rs.getString("group_code"),
                rs.getString("group_name"),
                rs.getString("description"),
                rs.getInt("sort_order"),
                rs.getBoolean("enabled"),
                rs.getString("last_command_id"),
                instant(rs, "created_at"),
                instant(rs, "updated_at"));
    }

    private static TypeRow readType(ResultSet rs) throws SQLException {
        return new TypeRow(
                rs.getString("type_code"),
                rs.getString("group_code"),
                rs.getString("type_name"),
                rs.getString("description"),
                rs.getInt("sort_order"),
                rs.getBoolean("enabled"),
                rs.getString("last_command_id"),
                instant(rs, "created_at"),
                instant(rs, "updated_at"));
    }

    private static CatalogRow readCatalog(ResultSet rs) throws SQLException {
        return new CatalogRow(
                rs.getString("definition_key"),
                rs.getString("group_code"),
                rs.getString("type_code"),
                rs.getString("last_command_id"),
                instant(rs, "created_at"),
                instant(rs, "updated_at"));
    }

    private void assertWriteAllowed(String sql, Object... args) {
        if (TianquanDataScopeContext.currentQueryScope() == null && TianquanDataScopeContext.currentActionScope() == null) {
            return;
        }
        jdbc.query(sql, (rs, index) -> {
            TianquanDataScopeContext.assertWriteAllowed(
                    rs.getLong("org_id"), rs.getLong("dept_id"), null, rs.getString("create_user_id"));
            return Boolean.TRUE;
        }, args);
    }

    private static OffsetDateTime stamp(Instant time) {
        return time.atOffset(ZoneOffset.UTC);
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        return Objects.requireNonNull(rs.getObject(column, OffsetDateTime.class)).toInstant();
    }

    public record GroupRow(String groupCode, String name, String description, int sortOrder, boolean enabled,
                           String lastCommandId, Instant createdAt, Instant updatedAt) { }

    public record TypeRow(String typeCode, String groupCode, String name, String description, int sortOrder, boolean enabled,
                          String lastCommandId, Instant createdAt, Instant updatedAt) { }

    public record CatalogRow(String definitionKey, String groupCode, String typeCode, String lastCommandId,
                             Instant createdAt, Instant updatedAt) { }

    private record LegacyDefinitionRow(String definitionKey, Instant latestAt) { }
}
