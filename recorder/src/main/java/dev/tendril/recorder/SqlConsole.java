package dev.tendril.recorder;

import org.springframework.context.ApplicationContext;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;

/**
 * SQL through the application's own {@link DataSource}: the schema (tables, columns, indexes) and statements typed in
 * the IDE. Read-only unless the IDE says otherwise: then only queries run, on a read-only connection whose transaction
 * is rolled back. Parameters are {@code :name} or {@code ?}, with values sent as {@code p.name} / {@code p.1}.
 */
final class SqlConsole {

    static final Set<String> READ_STATEMENTS = Set.of("select", "with", "show", "explain", "values", "describe", "desc", "table");
    static final int DEFAULT_MAX_ROWS = 500;

    private SqlConsole() {
    }

    /** The data source named by the form, else the application's only (or primary) one. */
    static DataSource dataSource(ApplicationContext context, String name) {
        Map<String, DataSource> all = context.getBeansOfType(DataSource.class);
        if (all.isEmpty()) {
            throw new IllegalStateException("The application has no DataSource");
        }
        if (name != null && !name.isEmpty()) {
            DataSource named = all.get(name);
            if (named == null) {
                throw new IllegalArgumentException("No DataSource named '" + name + "'; there are " + all.keySet());
            }
            return named;
        }
        DataSource unique = context.getBeanProvider(DataSource.class).getIfUnique();
        return unique != null ? unique : new TreeMap<>(all).firstEntry().getValue();
    }

    static String run(ApplicationContext context, Map<String, String> form) throws SQLException {
        String sql = form.getOrDefault("sql", "").strip();
        while (sql.endsWith(";")) {
            sql = sql.substring(0, sql.length() - 1).strip();
        }
        if (sql.isEmpty()) {
            throw new IllegalArgumentException("No statement");
        }
        boolean write = "true".equals(form.get("write"));
        String first = Values.firstWord(sql);
        if (!write && !READ_STATEMENTS.contains(first)) {
            throw new IllegalArgumentException("Read-only: only queries run here. Allow writes to run " + first.toUpperCase());
        }
        int maxRows = parseInt(form.get("maxRows"), DEFAULT_MAX_ROWS);
        Parsed parsed = parse(sql);
        DataSource dataSource = dataSource(context, form.get("dataSource"));

        long start = System.nanoTime();
        try (Connection connection = dataSource.getConnection()) {
            boolean autoCommit = connection.getAutoCommit();
            boolean readOnly = connection.isReadOnly();
            if (!write) {
                connection.setAutoCommit(false);
                try {
                    connection.setReadOnly(true);
                } catch (SQLException ignored) {
                    // a driver that cannot: the rollback below still undoes what the statement did
                }
            }
            try (PreparedStatement statement = connection.prepareStatement(parsed.sql)) {
                statement.setQueryTimeout(Values.TIMEOUT_SECONDS);
                statement.setMaxRows(maxRows + 1);
                for (int i = 0; i < parsed.names.size(); i++) {
                    String name = parsed.names.get(i);
                    String text = form.get("p." + name);
                    if (text == null) {
                        throw new IllegalArgumentException("No value for parameter " + (name.matches("\\d+") ? "?" + name : ":" + name));
                    }
                    statement.setObject(i + 1, Values.guess(text));
                }
                boolean hasRows = statement.execute();
                Json out = Json.object();
                if (hasRows) {
                    try (ResultSet rs = statement.getResultSet()) {
                        table(rs, maxRows, out);
                    }
                } else {
                    out.num("updateCount", statement.getUpdateCount());
                }
                return out.num("millis", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)).build();
            } finally {
                if (!write) {
                    connection.rollback();
                    try {
                        connection.setReadOnly(readOnly);
                    } catch (SQLException ignored) {
                        // as above
                    }
                    connection.setAutoCommit(autoCommit);
                }
            }
        }
    }

    /** Columns and rows of [rs] into [out], at most [maxRows] rows. */
    static void table(ResultSet rs, int maxRows, Json out) throws SQLException {
        ResultSetMetaData meta = rs.getMetaData();
        List<String> columns = new ArrayList<>();
        for (int i = 1; i <= meta.getColumnCount(); i++) {
            columns.add(meta.getColumnLabel(i));
        }
        List<List<String>> rows = new ArrayList<>();
        boolean truncated = false;
        while (rs.next()) {
            if (rows.size() == maxRows) {
                truncated = true;
                break;
            }
            List<String> row = new ArrayList<>(columns.size());
            for (int i = 1; i <= columns.size(); i++) {
                row.add(Values.show(rs.getObject(i)));
            }
            rows.add(row);
        }
        out.raw("columns", Json.strings(columns)).raw("rows", Json.rows(rows)).bool("truncated", truncated);
    }

    /** The data sources, and the tables and views of the one in use; with {@code table}, its columns and indexes. */
    static String schema(ApplicationContext context, Map<String, String> form) throws SQLException {
        DataSource dataSource = dataSource(context, form.get("dataSource"));
        Json out = Json.object().raw("dataSources", Json.strings(new ArrayList<>(new TreeMap<>(context.getBeansOfType(DataSource.class)).keySet())));
        try (Connection connection = dataSource.getConnection()) {
            DatabaseMetaData meta = connection.getMetaData();
            out.str("product", meta.getDatabaseProductName() + " " + meta.getDatabaseProductVersion());
            String table = form.get("table");
            if (table == null || table.isEmpty()) {
                List<List<String>> tables = tables(meta, connection.getCatalog(), connection.getSchema());
                if (tables.isEmpty()) {
                    tables = tables(meta, connection.getCatalog(), null);
                }
                return out.raw("tables", Json.rows(tables)).build();
            }
            String schema = emptyToNull(form.get("schema"));
            List<List<String>> columns = new ArrayList<>();
            Set<String> keys = new java.util.HashSet<>();
            try (ResultSet rs = meta.getPrimaryKeys(connection.getCatalog(), schema, table)) {
                while (rs.next()) {
                    keys.add(rs.getString("COLUMN_NAME"));
                }
            }
            Map<String, String> references = new java.util.HashMap<>();
            try (ResultSet rs = meta.getImportedKeys(connection.getCatalog(), schema, table)) {
                while (rs.next()) {
                    references.put(rs.getString("FKCOLUMN_NAME"), rs.getString("PKTABLE_NAME") + "." + rs.getString("PKCOLUMN_NAME"));
                }
            } catch (SQLException ignored) {
                // a view, or a driver that does not list foreign keys
            }
            try (ResultSet rs = meta.getColumns(connection.getCatalog(), schema, table, "%")) {
                while (rs.next()) {
                    String name = rs.getString("COLUMN_NAME");
                    String type = rs.getString("TYPE_NAME");
                    int size = rs.getInt("COLUMN_SIZE");
                    // name, type, nullability, "primary key" or "", the referenced table.column or ""
                    columns.add(List.of(name, size > 0 && size < 100_000 ? type + "(" + size + ")" : type,
                            "YES".equals(rs.getString("IS_NULLABLE")) ? "null" : "not null",
                            keys.contains(name) ? "primary key" : "", references.getOrDefault(name, "")));
                }
            }
            Map<String, List<String>> indexes = new LinkedHashMap<>();
            Map<String, Boolean> unique = new LinkedHashMap<>();
            try (ResultSet rs = meta.getIndexInfo(connection.getCatalog(), schema, table, false, true)) {
                while (rs.next()) {
                    String name = rs.getString("INDEX_NAME");
                    String column = rs.getString("COLUMN_NAME");
                    if (name == null || column == null) {
                        continue;
                    }
                    indexes.computeIfAbsent(name, k -> new ArrayList<>()).add(column);
                    unique.put(name, !rs.getBoolean("NON_UNIQUE"));
                }
            } catch (SQLException ignored) {
                // some drivers cannot list the indexes of a view
            }
            List<List<String>> indexRows = new ArrayList<>();
            indexes.forEach((name, cols) -> indexRows.add(List.of(name, String.join(", ", cols), unique.get(name) ? "unique" : "")));
            return out.raw("columns", Json.rows(columns)).raw("indexes", Json.rows(indexRows)).build();
        }
    }

    private static List<List<String>> tables(DatabaseMetaData meta, String catalog, String schema) throws SQLException {
        List<List<String>> tables = new ArrayList<>();
        try (ResultSet rs = meta.getTables(catalog, schema, "%", new String[]{"TABLE", "VIEW"})) {
            while (rs.next() && tables.size() < 2000) {
                String tableSchema = rs.getString("TABLE_SCHEM");
                if (schema == null && tableSchema != null && isSystemSchema(tableSchema)) {
                    continue;
                }
                tables.add(java.util.Arrays.asList(tableSchema, rs.getString("TABLE_NAME"), rs.getString("TABLE_TYPE")));
            }
        }
        return tables;
    }

    private static boolean isSystemSchema(String schema) {
        String s = schema.toLowerCase(java.util.Locale.ROOT);
        return s.equals("information_schema") || s.equals("pg_catalog") || s.equals("sys") || s.equals("mysql")
                || s.equals("performance_schema");
    }

    /** A statement with {@code :name} parameters turned into {@code ?}, and the parameter of each {@code ?} in order. */
    record Parsed(String sql, List<String> names) {
    }

    /**
     * Finds {@code :name} and {@code ?} outside quotes and comments; {@code ::type} (a PostgreSQL cast) is left alone.
     * A {@code ?} is named by its position (1, 2, ...), a {@code ?2} by its number.
     */
    static Parsed parse(String sql) {
        StringBuilder out = new StringBuilder(sql.length());
        List<String> names = new ArrayList<>();
        int positional = 0;
        int i = 0;
        while (i < sql.length()) {
            char c = sql.charAt(i);
            if (c == '\'' || c == '"' || c == '`') {
                int end = sql.indexOf(c, i + 1);
                end = end < 0 ? sql.length() : end + 1;
                out.append(sql, i, end);
                i = end;
            } else if (c == '-' && sql.startsWith("--", i)) {
                int end = sql.indexOf('\n', i);
                end = end < 0 ? sql.length() : end;
                out.append(sql, i, end);
                i = end;
            } else if (c == '/' && sql.startsWith("/*", i)) {
                int end = sql.indexOf("*/", i + 2);
                end = end < 0 ? sql.length() : end + 2;
                out.append(sql, i, end);
                i = end;
            } else if (c == ':' && i + 1 < sql.length() && sql.charAt(i + 1) == ':') {
                out.append("::");
                i += 2;
            } else if (c == ':' && i + 1 < sql.length() && Character.isJavaIdentifierStart(sql.charAt(i + 1))
                    && (i == 0 || !Character.isLetterOrDigit(sql.charAt(i - 1)))) {
                int end = i + 1;
                while (end < sql.length() && Character.isJavaIdentifierPart(sql.charAt(end))) {
                    end++;
                }
                names.add(sql.substring(i + 1, end));
                out.append('?');
                i = end;
            } else if (c == '?') {
                int end = i + 1;
                while (end < sql.length() && Character.isDigit(sql.charAt(end))) {
                    end++;
                }
                // ?1 (Spring Data's native queries) is named by its number, a plain ? by its position
                names.add(end > i + 1 ? sql.substring(i + 1, end) : String.valueOf(++positional));
                out.append('?');
                i = end;
            } else {
                out.append(c);
                i++;
            }
        }
        return new Parsed(out.toString(), names);
    }

    static int parseInt(String text, int fallback) {
        try {
            int value = text == null ? fallback : Integer.parseInt(text.trim());
            return value > 0 ? Math.min(value, 10_000) : fallback;
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static String emptyToNull(String s) {
        return s == null || s.isEmpty() ? null : s;
    }
}
