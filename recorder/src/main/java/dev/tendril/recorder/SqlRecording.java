package dev.tendril.recorder;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

/** Counts synchronous JDBC executions on the servlet request thread. */
final class SqlRecording {
    private static final ThreadLocal<SqlRecording> CURRENT = new ThreadLocal<>();
    private static final Pattern SIMPLE_SQL = Pattern.compile("[a-zA-Z0-9_?,.()=*+<>!/%\\s-]+");
    private static final int MAX_GROUPS = 20;
    /** Distinct statement texts counted per request; the rest are counted together. */
    private static final int MAX_STATEMENTS = 200;
    /** By statement text: a map lookup on the JDBC thread; the templates are worked out on the sender thread. */
    private final Map<String, Stats> statements = new LinkedHashMap<>();
    private final Stats other = new Stats();

    static SqlRecording begin() {
        SqlRecording recording = new SqlRecording();
        CURRENT.set(recording);
        return recording;
    }

    /** Continues [recording] on this thread: the async dispatch that completes a request. */
    static void resume(SqlRecording recording) {
        CURRENT.set(recording);
    }

    static void end() {
        CURRENT.remove();
    }

    static Connection wrap(Connection connection) {
        if (CURRENT.get() == null || connection == null) return connection;
        return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[]{Connection.class},
                (proxy, method, args) -> {
                    Object result = invoke(connection, method, args);
                    if ((method.getName().equals("prepareStatement") || method.getName().equals("prepareCall"))
                            && result instanceof PreparedStatement statement && args[0] instanceof String sql) {
                        return wrap(statement, sql, (Connection) proxy);
                    }
                    return result;
                });
    }

    private static PreparedStatement wrap(PreparedStatement statement, String sql, Connection connection) {
        if (!(statement instanceof CallableStatement)) {
            return new RecordedPreparedStatement(statement, sql, connection);
        }
        // stored procedures are rare: a proxy keeps the many CallableStatement methods without writing them out
        return (PreparedStatement) Proxy.newProxyInstance(CallableStatement.class.getClassLoader(), new Class<?>[]{CallableStatement.class},
                (proxy, method, args) -> {
                    String name = method.getName();
                    if (name.equals("getConnection")) return connection;
                    if (method.getParameterCount() != 0 || !name.startsWith("execute")) {
                        return invoke(statement, method, args);
                    }
                    long started = System.nanoTime();
                    try {
                        return invoke(statement, method, args);
                    } finally {
                        executed(sql, System.nanoTime() - started);
                    }
                });
    }

    /** Counts an execution of [sql] that took [nanos] for the request running on this thread, if one is recorded. */
    static void executed(String sql, long nanos) {
        SqlRecording recording = CURRENT.get();
        if (recording != null) {
            recording.add(sql, nanos);
        }
    }

    private static Object invoke(Object target, Method method, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException failure) {
            throw failure.getCause();
        }
    }

    private void add(String sql, long nanos) {
        Stats stats = statements.get(sql);
        if (stats == null) {
            stats = statements.size() < MAX_STATEMENTS ? new Stats() : other;
            if (stats != other) {
                for (StackTraceElement frame : Thread.currentThread().getStackTrace()) {
                    String name = frame.getClassName();
                    if (!name.startsWith("org.springframework.") && !name.startsWith("dev.tendril.recorder.")
                            && !name.contains("$$") && (name.contains("Repository") || name.endsWith("Dao") || name.endsWith("DAO"))) {
                        stats.caller = name + "#" + frame.getMethodName();
                        break;
                    }
                }
                statements.put(sql, stats);
            }
        }
        stats.count++;
        stats.nanos += nanos;
    }

    private static String displayTemplate(String sql) {
        if (sql.length() > 512 || !SIMPLE_SQL.matcher(sql).matches() || sql.contains("--") || sql.contains("/*")) {
            return "SQL text omitted";
        }
        return sql.replaceAll("(?i)(?<![a-z0-9_])(?:0x[0-9a-f]+|0b[01]+|[0-9]+(?:\\.[0-9]+)?(?:e[+-]?[0-9]+)?)", "?")
                .replaceAll("\\s+", " ").strip();
    }

    /** Groups the statements by template (on the sender thread: this is the costly part) and adds them to [event]. */
    void writeTo(Json event) {
        if (statements.isEmpty() && other.count == 0) return;
        Map<String, Stats> groups = new LinkedHashMap<>();
        Stats rest = new Stats();
        rest.count = other.count;
        rest.nanos = other.nanos;
        for (Map.Entry<String, Stats> entry : statements.entrySet()) {
            String template;
            try {
                template = displayTemplate(entry.getKey());
            } catch (RuntimeException e) {
                template = "SQL text omitted";
            }
            Stats group = groups.get(template);
            if (group == null && groups.size() < MAX_GROUPS) {
                group = new Stats();
                groups.put(template, group);
            }
            Stats target = group != null ? group : rest;
            if (target.count == 0) target.caller = entry.getValue().caller;
            else if (!java.util.Objects.equals(target.caller, entry.getValue().caller)) target.caller = null;
            target.count += entry.getValue().count;
            target.nanos += entry.getValue().nanos;
        }
        var summaries = groups.entrySet().stream().map(entry -> entry.getValue().summary(entry.getKey()))
                .collect(java.util.stream.Collectors.toCollection(java.util.ArrayList::new));
        if (rest.count > 0) summaries.add(rest.summary("Other SQL templates"));
        event.objects("sql", summaries);
    }

    private static final class Stats {
        private long count;
        private long nanos;
        private String caller;

        Json summary(String template) {
            return Json.object().str("template", template).str("caller", caller).num("count", count).num("durationMicros", nanos / 1_000);
        }
    }
}
