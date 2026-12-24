package top.egon.cola.platform.tianji.agent.infrastructure.persistence;

import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;

import javax.sql.DataSource;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.StringReader;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.CRC32;

/**
 * Pure-JDBC versioned SQL migration runner compatible with Tianji's schema history tables and CRC32 verifiers.
 */
public final class TianjiSqlMigrationRunner {
    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z_][A-Za-z0-9_]{0,62}");
    private static final Pattern MIGRATION_FILE = Pattern.compile("^V([0-9]+(?:[._][0-9]+)*)__(.+)\\.sql$");
    private static final Pattern DOLLAR_QUOTE_TAG = Pattern.compile("^\\$(?:[A-Za-z_\\u0080-\\uffff][A-Za-z0-9_\\u0080-\\uffff]*)?\\$");
    private static final String BASELINE_DESCRIPTION = "<< Flyway Baseline >>";

    private final DataSource dataSource;
    private final List<String> schemas;
    private final String defaultSchema;
    private final boolean createSchemas;
    private final String table;
    private final List<String> locations;
    private final Map<String, String> placeholders;
    private final String target;
    private final boolean baselineOnMigrate;
    private final String baselineVersion;

    private TianjiSqlMigrationRunner(Builder builder) {
        this.dataSource = Objects.requireNonNull(builder.dataSource, "dataSource is required");
        this.schemas = List.copyOf(builder.schemas);
        String resolvedDefault = builder.defaultSchema;
        if (resolvedDefault == null || resolvedDefault.isBlank()) {
            resolvedDefault = this.schemas.isEmpty() ? "public" : this.schemas.getFirst();
        }
        this.defaultSchema = requireIdentifier(resolvedDefault, "defaultSchema");
        for (String schema : this.schemas) {
            requireIdentifier(schema, "schema");
        }
        this.createSchemas = builder.createSchemas;
        this.table = requireIdentifier(builder.table, "table");
        this.locations = builder.locations.isEmpty() ? List.of("classpath:db/migration") : List.copyOf(builder.locations);
        this.placeholders = Map.copyOf(builder.placeholders);
        this.target = normalizeTarget(builder.target);
        this.baselineOnMigrate = builder.baselineOnMigrate;
        this.baselineVersion = Objects.requireNonNull(builder.baselineVersion, "baselineVersion is required").replace('_', '.');
    }

    public static Builder configure() {
        return new Builder();
    }

    public void baseline() {
        try (Connection connection = dataSource.getConnection()) {
            boolean originalAutoCommit = connection.getAutoCommit();
            try {
                if (!originalAutoCommit) {
                    connection.setAutoCommit(true);
                }
                configureSearchPath(connection);
                ensureSchemasAndHistoryTable(connection);
                List<AppliedRow> existing = readHistory(connection);
                if (!existing.isEmpty()) {
                    boolean hasBaselineOrMigration = existing.stream().anyMatch(row -> row.version() != null);
                    if (hasBaselineOrMigration) {
                        throw new IllegalStateException("Unable to baseline history table "
                                + qualifiedHistoryTable() + " as it already contains migrations");
                    }
                }
                int rank = existing.stream().mapToInt(AppliedRow::installedRank).max().orElse(0) + 1;
                insertHistoryRow(connection, rank, baselineVersion, BASELINE_DESCRIPTION, "BASELINE",
                        BASELINE_DESCRIPTION, null, currentUser(connection), 0, true);
            } finally {
                restoreAutoCommit(connection, originalAutoCommit);
            }
        } catch (SQLException failure) {
            throw new IllegalStateException("Failed to baseline " + qualifiedHistoryTable(), failure);
        }
    }

    public MigrateResult migrate() {
        List<ResolvedMigration> migrations = resolveMigrations();
        try (Connection connection = dataSource.getConnection()) {
            boolean originalAutoCommit = connection.getAutoCommit();
            try {
                if (!originalAutoCommit) {
                    connection.setAutoCommit(true);
                }
                configureSearchPath(connection);
                boolean hadObjectsBeforeHistory = false;
                if (!historyTableExists(connection)) {
                    hadObjectsBeforeHistory = schemaExists(connection, defaultSchema) && schemaHasNonHistoryObjects(connection);
                }
                ensureSchemasAndHistoryTable(connection);

                List<AppliedRow> history = readHistory(connection);
                for (AppliedRow row : history) {
                    if (!row.success()) {
                        throw new IllegalStateException("History table " + qualifiedHistoryTable()
                                + " contains failed migration version " + row.version());
                    }
                }

                int maxRank = history.stream().mapToInt(AppliedRow::installedRank).max().orElse(0);
                String activeBaselineVersion = null;
                String maxAppliedSqlVersion = null;
                Map<String, AppliedRow> appliedSql = new LinkedHashMap<>();
                for (AppliedRow row : history) {
                    if ("BASELINE".equals(row.type()) && row.version() != null) {
                        activeBaselineVersion = row.version();
                    } else if ("SQL".equals(row.type()) && row.version() != null) {
                        appliedSql.put(row.version(), row);
                        if (maxAppliedSqlVersion == null || compareVersions(row.version(), maxAppliedSqlVersion) > 0) {
                            maxAppliedSqlVersion = row.version();
                        }
                    }
                }

                if (history.isEmpty() && baselineOnMigrate && hadObjectsBeforeHistory) {
                    maxRank++;
                    insertHistoryRow(connection, maxRank, baselineVersion, BASELINE_DESCRIPTION, "BASELINE",
                            BASELINE_DESCRIPTION, null, currentUser(connection), 0, true);
                    activeBaselineVersion = baselineVersion;
                }

                String installedBy = currentUser(connection);
                int executed = 0;
                for (ResolvedMigration migration : migrations) {
                    if (target != null && compareVersions(migration.version(), target) > 0) {
                        continue;
                    }
                    if (appliedSql.containsKey(migration.version())) {
                        continue;
                    }
                    if (activeBaselineVersion != null && compareVersions(migration.version(), activeBaselineVersion) <= 0) {
                        continue;
                    }
                    if (maxAppliedSqlVersion != null && compareVersions(migration.version(), maxAppliedSqlVersion) < 0) {
                        throw new IllegalStateException("Detected resolved migration not applied to database: "
                                + migration.version() + " (current version " + maxAppliedSqlVersion + ")");
                    }

                    String renderedSql = applyPlaceholders(migration.rawSql(), placeholders);
                    List<String> statements = splitSqlStatements(renderedSql);
                    int nextRank = ++maxRank;
                    Instant started = Instant.now();
                    connection.setAutoCommit(false);
                    try {
                        configureLocalSearchPath(connection);
                        try (Statement statement = connection.createStatement()) {
                            for (String sql : statements) {
                                statement.execute(sql);
                            }
                        }
                        int elapsedMs = (int) Math.min(Integer.MAX_VALUE, Math.max(0L, Duration.between(started, Instant.now()).toMillis()));
                        insertHistoryRow(connection, nextRank, migration.version(), migration.description(), "SQL",
                                migration.script(), migration.checksum(), installedBy, elapsedMs, true);
                        connection.commit();
                    } catch (SQLException | RuntimeException executionFailure) {
                        try {
                            connection.rollback();
                        } catch (SQLException suppressed) {
                            executionFailure.addSuppressed(suppressed);
                        }
                        throw executionFailure;
                    } finally {
                        connection.setAutoCommit(true);
                    }
                    maxAppliedSqlVersion = migration.version();
                    executed++;
                }
                return new MigrateResult(executed);
            } finally {
                restoreAutoCommit(connection, originalAutoCommit);
            }
        } catch (SQLException failure) {
            throw new IllegalStateException("Failed to migrate " + qualifiedHistoryTable(), failure);
        }
    }

    public void validate() {
        List<ResolvedMigration> migrations = resolveMigrations();
        Map<String, ResolvedMigration> byVersion = new LinkedHashMap<>();
        for (ResolvedMigration migration : migrations) {
            byVersion.put(migration.version(), migration);
        }
        try (Connection connection = dataSource.getConnection()) {
            boolean originalAutoCommit = connection.getAutoCommit();
            try {
                if (!historyTableExists(connection)) {
                    boolean hasExpected = migrations.stream()
                            .anyMatch(m -> target == null || compareVersions(m.version(), target) <= 0);
                    if (hasExpected) {
                        throw new IllegalStateException("Schema history table does not exist: " + qualifiedHistoryTable());
                    }
                    return;
                }
                List<AppliedRow> history = readHistory(connection);
                String activeBaselineVersion = null;
                Map<String, AppliedRow> appliedSql = new LinkedHashMap<>();
                for (AppliedRow row : history) {
                    if (!row.success()) {
                        throw new IllegalStateException("Detected failed migration in " + qualifiedHistoryTable()
                                + ": version " + row.version());
                    }
                    if ("BASELINE".equals(row.type()) && row.version() != null) {
                        activeBaselineVersion = row.version();
                    } else if ("SQL".equals(row.type()) && row.version() != null) {
                        ResolvedMigration resolved = byVersion.get(row.version());
                        if (resolved == null) {
                            if (target == null || compareVersions(row.version(), target) <= 0) {
                                throw new IllegalStateException("Applied migration not resolved locally: " + row.version());
                            }
                            continue;
                        }
                        if (!Objects.equals(resolved.checksum(), row.checksum())
                                || !Objects.equals(resolved.script(), row.script())) {
                            throw new IllegalStateException("Migration checksum/script mismatch for version "
                                    + row.version() + " in " + qualifiedHistoryTable());
                        }
                        appliedSql.put(row.version(), row);
                    }
                }
                for (ResolvedMigration migration : migrations) {
                    if (target != null && compareVersions(migration.version(), target) > 0) {
                        continue;
                    }
                    if (activeBaselineVersion != null && compareVersions(migration.version(), activeBaselineVersion) <= 0) {
                        continue;
                    }
                    if (!appliedSql.containsKey(migration.version())) {
                        throw new IllegalStateException("Detected resolved migration not applied to database: "
                                + migration.version() + " (" + migration.script() + ")");
                    }
                }
            } finally {
                restoreAutoCommit(connection, originalAutoCommit);
            }
        } catch (SQLException failure) {
            throw new IllegalStateException("Failed to validate " + qualifiedHistoryTable(), failure);
        }
    }

    public MigrationInfoService info() {
        try (Connection connection = dataSource.getConnection()) {
            if (!historyTableExists(connection)) {
                return new MigrationInfoService(null);
            }
            List<AppliedRow> history = readHistory(connection);
            AppliedRow current = null;
            for (AppliedRow row : history) {
                if (row.success() && row.version() != null) {
                    current = row;
                }
            }
            return new MigrationInfoService(current == null ? null : new MigrationInfo(new MigrationVersion(current.version())));
        } catch (SQLException failure) {
            throw new IllegalStateException("Failed to read migration info from " + qualifiedHistoryTable(), failure);
        }
    }

    public static int calculateChecksum(String rawSql) {
        CRC32 crc = new CRC32();
        try (BufferedReader reader = new BufferedReader(new StringReader(rawSql))) {
            String line;
            boolean first = true;
            while ((line = reader.readLine()) != null) {
                if (first && line.startsWith("\ufeff")) {
                    line = line.substring(1);
                }
                first = false;
                crc.update(line.getBytes(StandardCharsets.UTF_8));
            }
        } catch (IOException impossible) {
            throw new IllegalStateException("Unable to calculate SQL migration checksum", impossible);
        }
        return (int) crc.getValue();
    }

    static List<String> splitSqlStatements(String sql) {
        List<String> statements = new ArrayList<>();
        int length = sql.length();
        int statementStart = 0;
        int index = 0;
        while (index < length) {
            char current = sql.charAt(index);
            if (current == '-' && index + 1 < length && sql.charAt(index + 1) == '-') {
                index += 2;
                while (index < length && sql.charAt(index) != '\n' && sql.charAt(index) != '\r') {
                    index++;
                }
                continue;
            }
            if (current == '/' && index + 1 < length && sql.charAt(index + 1) == '*') {
                int depth = 1;
                index += 2;
                while (index < length && depth > 0) {
                    if (sql.charAt(index) == '/' && index + 1 < length && sql.charAt(index + 1) == '*') {
                        depth++;
                        index += 2;
                    } else if (sql.charAt(index) == '*' && index + 1 < length && sql.charAt(index + 1) == '/') {
                        depth--;
                        index += 2;
                    } else {
                        index++;
                    }
                }
                if (depth != 0) {
                    throw new IllegalStateException("Unterminated SQL block comment");
                }
                continue;
            }
            if (current == '\'') {
                boolean escapeLiteral = index > 0
                        && (sql.charAt(index - 1) == 'E' || sql.charAt(index - 1) == 'e')
                        && (index == 1 || !isIdentifierChar(sql.charAt(index - 2)));
                index++;
                boolean closed = false;
                while (index < length) {
                    char ch = sql.charAt(index);
                    if (escapeLiteral && ch == '\\') {
                        index += 2;
                        continue;
                    }
                    if (ch == '\'') {
                        if (index + 1 < length && sql.charAt(index + 1) == '\'') {
                            index += 2;
                            continue;
                        }
                        index++;
                        closed = true;
                        break;
                    }
                    index++;
                }
                if (!closed) {
                    throw new IllegalStateException("Unterminated SQL string literal");
                }
                continue;
            }
            if (current == '"') {
                index++;
                boolean closed = false;
                while (index < length) {
                    if (sql.charAt(index) == '"') {
                        if (index + 1 < length && sql.charAt(index + 1) == '"') {
                            index += 2;
                            continue;
                        }
                        index++;
                        closed = true;
                        break;
                    }
                    index++;
                }
                if (!closed) {
                    throw new IllegalStateException("Unterminated SQL quoted identifier");
                }
                continue;
            }
            if (current == '$') {
                Matcher matcher = DOLLAR_QUOTE_TAG.matcher(sql.subSequence(index, length));
                if (matcher.find()) {
                    String tag = matcher.group();
                    int end = sql.indexOf(tag, index + tag.length());
                    if (end < 0) {
                        throw new IllegalStateException("Unterminated PostgreSQL dollar-quoted block: " + tag);
                    }
                    index = end + tag.length();
                    continue;
                }
            }
            if (current == ';') {
                String candidate = sql.substring(statementStart, index);
                if (hasExecutableTokens(candidate)) {
                    statements.add(candidate.trim());
                }
                statementStart = index + 1;
            }
            index++;
        }
        String tail = sql.substring(statementStart);
        if (hasExecutableTokens(tail)) {
            statements.add(tail.trim());
        }
        return List.copyOf(statements);
    }

    static int compareVersions(String left, String right) {
        String[] leftParts = left.split("[._]");
        String[] rightParts = right.split("[._]");
        int max = Math.max(leftParts.length, rightParts.length);
        for (int i = 0; i < max; i++) {
            BigInteger a = i < leftParts.length ? new BigInteger(leftParts[i]) : BigInteger.ZERO;
            BigInteger b = i < rightParts.length ? new BigInteger(rightParts[i]) : BigInteger.ZERO;
            int cmp = a.compareTo(b);
            if (cmp != 0) {
                return cmp;
            }
        }
        return 0;
    }

    private static boolean hasExecutableTokens(String candidate) {
        int len = candidate.length();
        int i = 0;
        while (i < len) {
            char c = candidate.charAt(i);
            if (Character.isWhitespace(c) || c == '\ufeff') {
                i++;
                continue;
            }
            if (c == '-' && i + 1 < len && candidate.charAt(i + 1) == '-') {
                i += 2;
                while (i < len && candidate.charAt(i) != '\n' && candidate.charAt(i) != '\r') {
                    i++;
                }
                continue;
            }
            if (c == '/' && i + 1 < len && candidate.charAt(i + 1) == '*') {
                int depth = 1;
                i += 2;
                while (i < len && depth > 0) {
                    if (candidate.charAt(i) == '/' && i + 1 < len && candidate.charAt(i + 1) == '*') {
                        depth++;
                        i += 2;
                    } else if (candidate.charAt(i) == '*' && i + 1 < len && candidate.charAt(i + 1) == '/') {
                        depth--;
                        i += 2;
                    } else {
                        i++;
                    }
                }
                continue;
            }
            return true;
        }
        return false;
    }

    private static boolean isIdentifierChar(char ch) {
        return Character.isLetterOrDigit(ch) || ch == '_' || ch == '$';
    }

    private static String applyPlaceholders(String rawSql, Map<String, String> placeholders) {
        String resolved = rawSql.startsWith("\ufeff") ? rawSql.substring(1) : rawSql;
        for (Map.Entry<String, String> entry : placeholders.entrySet()) {
            resolved = resolved.replace("${" + entry.getKey() + "}", entry.getValue());
        }
        return resolved;
    }

    private List<ResolvedMigration> resolveMigrations() {
        PathMatchingResourcePatternResolver resolver = new PathMatchingResourcePatternResolver(
                TianjiSqlMigrationRunner.class.getClassLoader());
        Map<String, ResolvedMigration> discovered = new LinkedHashMap<>();
        for (String location : locations) {
            if (location.startsWith("filesystem:")) {
                Path directory = Path.of(location.substring("filesystem:".length()));
                if (!Files.isDirectory(directory)) {
                    continue;
                }
                try (Stream<Path> paths = Files.list(directory)) {
                    for (Path file : paths.filter(Files::isRegularFile).sorted().toList()) {
                        String name = file.getFileName().toString();
                        String rawSql = Files.readString(file, StandardCharsets.UTF_8);
                        registerMigration(discovered, name, rawSql);
                    }
                } catch (IOException failure) {
                    throw new IllegalStateException("Failed to scan filesystem migration location: " + location, failure);
                }
            } else {
                String path = location;
                if (path.startsWith("classpath*:")) {
                    path = path.substring("classpath*:".length());
                } else if (path.startsWith("classpath:")) {
                    path = path.substring("classpath:".length());
                }
                while (path.startsWith("/")) {
                    path = path.substring(1);
                }
                while (path.endsWith("/")) {
                    path = path.substring(0, path.length() - 1);
                }
                try {
                    Resource[] resources = resolver.getResources("classpath*:" + path + "/*.sql");
                    for (Resource resource : resources) {
                        String filename = resource.getFilename();
                        if (filename == null) {
                            continue;
                        }
                        try (InputStream stream = resource.getInputStream()) {
                            String rawSql = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
                            registerMigration(discovered, filename, rawSql);
                        }
                    }
                } catch (IOException failure) {
                    throw new IllegalStateException("Failed to scan classpath migration location: " + location, failure);
                }
            }
        }
        List<ResolvedMigration> sorted = new ArrayList<>(discovered.values());
        sorted.sort((left, right) -> compareVersions(left.version(), right.version()));
        return List.copyOf(sorted);
    }

    private static void registerMigration(Map<String, ResolvedMigration> discovered, String filename, String rawSql) {
        Matcher matcher = MIGRATION_FILE.matcher(filename);
        if (!matcher.matches()) {
            return;
        }
        String version = matcher.group(1).replace('_', '.');
        String description = matcher.group(2).replace('_', ' ');
        if (description.length() > 200) {
            description = description.substring(0, 200);
        }
        int checksum = calculateChecksum(rawSql);
        ResolvedMigration candidate = new ResolvedMigration(version, description, filename, rawSql, checksum);
        ResolvedMigration existing = discovered.putIfAbsent(version, candidate);
        if (existing != null && (existing.checksum() != candidate.checksum() || !existing.script().equals(candidate.script()))) {
            throw new IllegalStateException("Conflicting SQL migrations for version " + version
                    + ": " + existing.script() + " vs " + candidate.script());
        }
    }

    private void configureSearchPath(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute("SET search_path TO " + searchPathClause());
        }
    }

    private void configureLocalSearchPath(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute("SET LOCAL search_path TO " + searchPathClause());
        }
    }

    private String searchPathClause() {
        LinkedHashSet<String> ordered = new LinkedHashSet<>();
        ordered.add(quoteIdentifier(defaultSchema));
        for (String schema : schemas) {
            ordered.add(quoteIdentifier(schema));
        }
        ordered.add(quoteIdentifier("public"));
        return String.join(", ", ordered);
    }

    private void ensureSchemasAndHistoryTable(Connection connection) throws SQLException {
        if (createSchemas) {
            List<String> toCreate = schemas.isEmpty() ? List.of(defaultSchema) : schemas;
            try (Statement statement = connection.createStatement()) {
                for (String schema : toCreate) {
                    statement.execute("CREATE SCHEMA IF NOT EXISTS " + quoteIdentifier(schema));
                }
            }
        }
        if (!historyTableExists(connection)) {
            String pkName = quoteIdentifier(table + "_pk");
            String idxName = quoteIdentifier(table + "_s_idx");
            try (Statement statement = connection.createStatement()) {
                statement.execute("CREATE TABLE IF NOT EXISTS " + qualifiedHistoryTable() + " ("
                        + "installed_rank integer NOT NULL, "
                        + "version varchar(50), "
                        + "description varchar(200) NOT NULL, "
                        + "type varchar(20) NOT NULL, "
                        + "script varchar(1000) NOT NULL, "
                        + "checksum integer, "
                        + "installed_by varchar(100) NOT NULL, "
                        + "installed_on timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP, "
                        + "execution_time integer NOT NULL, "
                        + "success boolean NOT NULL, "
                        + "CONSTRAINT " + pkName + " PRIMARY KEY (installed_rank))");
                statement.execute("CREATE INDEX IF NOT EXISTS " + idxName
                        + " ON " + qualifiedHistoryTable() + " (success)");
            }
        }
    }

    private boolean schemaExists(Connection connection, String schemaName) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement(
                "SELECT EXISTS (SELECT 1 FROM pg_catalog.pg_namespace WHERE nspname = ?)")) {
            ps.setString(1, schemaName);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() && rs.getBoolean(1);
            }
        }
    }

    private boolean historyTableExists(Connection connection) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement("""
                SELECT EXISTS (
                    SELECT 1 FROM pg_catalog.pg_class c
                    JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
                    WHERE n.nspname = ? AND c.relname = ? AND c.relkind IN ('r', 'p')
                )
                """)) {
            ps.setString(1, defaultSchema);
            ps.setString(2, table);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() && rs.getBoolean(1);
            }
        }
    }

    private boolean schemaHasNonHistoryObjects(Connection connection) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement("""
                SELECT EXISTS (
                    SELECT 1 FROM pg_catalog.pg_class c
                    JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
                    WHERE n.nspname = ? AND c.relname <> ? AND c.relkind IN ('r', 'p', 'v', 'm', 'S')
                )
                """)) {
            ps.setString(1, defaultSchema);
            ps.setString(2, table);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() && rs.getBoolean(1);
            }
        }
    }

    private List<AppliedRow> readHistory(Connection connection) throws SQLException {
        List<AppliedRow> rows = new ArrayList<>();
        String query = "SELECT installed_rank, version, description, type, script, checksum, success FROM "
                + qualifiedHistoryTable() + " ORDER BY installed_rank";
        try (Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery(query)) {
            while (rs.next()) {
                Integer checksum = rs.getObject("checksum") == null ? null : rs.getInt("checksum");
                rows.add(new AppliedRow(
                        rs.getInt("installed_rank"),
                        rs.getString("version"),
                        rs.getString("description"),
                        rs.getString("type"),
                        rs.getString("script"),
                        checksum,
                        rs.getBoolean("success")));
            }
        }
        return rows;
    }

    private void insertHistoryRow(Connection connection, int installedRank, String version, String description,
                                  String type, String script, Integer checksum, String installedBy,
                                  int executionTime, boolean success) throws SQLException {
        String insert = "INSERT INTO " + qualifiedHistoryTable()
                + " (installed_rank, version, description, type, script, checksum, installed_by, execution_time, success)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (PreparedStatement ps = connection.prepareStatement(insert)) {
            ps.setInt(1, installedRank);
            if (version == null) {
                ps.setNull(2, Types.VARCHAR);
            } else {
                ps.setString(2, version);
            }
            ps.setString(3, description);
            ps.setString(4, type);
            ps.setString(5, script);
            if (checksum == null) {
                ps.setNull(6, Types.INTEGER);
            } else {
                ps.setInt(6, checksum);
            }
            ps.setString(7, installedBy);
            ps.setInt(8, executionTime);
            ps.setBoolean(9, success);
            ps.executeUpdate();
        }
    }

    private static String currentUser(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery("SELECT current_user")) {
            if (rs.next()) {
                String user = rs.getString(1);
                if (user != null && !user.isBlank()) {
                    return user.length() > 100 ? user.substring(0, 100) : user;
                }
            }
        }
        return "unknown";
    }

    private static void restoreAutoCommit(Connection connection, boolean originalAutoCommit) {
        try {
            if (!connection.isClosed() && connection.getAutoCommit() != originalAutoCommit) {
                connection.setAutoCommit(originalAutoCommit);
            }
        } catch (SQLException ignored) {
            // Connection closing handles cleanup on transport failure.
        }
    }

    private String qualifiedHistoryTable() {
        return quoteIdentifier(defaultSchema) + "." + quoteIdentifier(table);
    }

    private static String requireIdentifier(String value, String field) {
        if (value == null || !IDENTIFIER.matcher(value).matches()) {
            throw new IllegalArgumentException("Invalid SQL identifier for " + field + ": " + value);
        }
        return value;
    }

    private static String quoteIdentifier(String identifier) {
        return '"' + identifier + '"';
    }

    private static String normalizeTarget(String rawTarget) {
        if (rawTarget == null || rawTarget.isBlank()
                || "latest".equalsIgnoreCase(rawTarget)
                || "current".equalsIgnoreCase(rawTarget)) {
            return null;
        }
        return rawTarget.trim().replace('_', '.');
    }

    private record ResolvedMigration(String version, String description, String script, String rawSql, int checksum) {
    }

    private record AppliedRow(int installedRank, String version, String description, String type,
                              String script, Integer checksum, boolean success) {
    }

    public static final class MigrateResult {
        public final int migrationsExecuted;

        public MigrateResult(int migrationsExecuted) {
            this.migrationsExecuted = migrationsExecuted;
        }

        public int migrationsExecuted() {
            return migrationsExecuted;
        }
    }

    public record MigrationVersion(String version) {
        public String getVersion() {
            return version;
        }
    }

    public record MigrationInfo(MigrationVersion version) {
        public MigrationVersion getVersion() {
            return version;
        }
    }

    public record MigrationInfoService(MigrationInfo current) {
    }

    public static final class Builder {
        private DataSource dataSource;
        private List<String> schemas = List.of();
        private String defaultSchema;
        private boolean createSchemas = true;
        private String table = "flyway_schema_history";
        private List<String> locations = List.of();
        private Map<String, String> placeholders = Map.of();
        private String target;
        private boolean baselineOnMigrate;
        private String baselineVersion = "1";

        private Builder() {
        }

        public Builder dataSource(DataSource dataSource) {
            this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
            return this;
        }

        public Builder schemas(String... schemas) {
            this.schemas = schemas == null ? List.of() : Arrays.asList(schemas);
            return this;
        }

        public Builder defaultSchema(String defaultSchema) {
            this.defaultSchema = defaultSchema;
            return this;
        }

        public Builder createSchemas(boolean createSchemas) {
            this.createSchemas = createSchemas;
            return this;
        }

        public Builder table(String table) {
            this.table = Objects.requireNonNull(table, "table");
            return this;
        }

        public Builder locations(String... locations) {
            this.locations = locations == null ? List.of() : Arrays.asList(locations);
            return this;
        }

        public Builder placeholders(Map<String, String> placeholders) {
            this.placeholders = placeholders == null ? Map.of() : Map.copyOf(placeholders);
            return this;
        }

        public Builder target(String target) {
            this.target = target;
            return this;
        }

        public Builder baselineOnMigrate(boolean baselineOnMigrate) {
            this.baselineOnMigrate = baselineOnMigrate;
            return this;
        }

        public Builder baselineVersion(String baselineVersion) {
            this.baselineVersion = Objects.requireNonNull(baselineVersion, "baselineVersion");
            return this;
        }

        public Builder cleanDisabled(boolean cleanDisabled) {
            return this;
        }

        public Builder lockRetryCount(int lockRetryCount) {
            return this;
        }

        public TianjiSqlMigrationRunner load() {
            return new TianjiSqlMigrationRunner(this);
        }
    }
}
