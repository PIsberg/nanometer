package nanometer.storage;

import nanometer.json.Json;
import org.jspecify.annotations.Nullable;
import se.deversity.vibetags.annotations.AIObservability;
import se.deversity.vibetags.annotations.AIPublicAPI;
import se.deversity.vibetags.annotations.AIThreadSafe;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Embedded SQLite analytics and query service executing safe read-only SQL queries on metrics.db.
 */
@AIObservability(metrics = {"executionTimeMs"})
@AIPublicAPI(reason = "Public interface for querying SQLite telemetry metrics database")
@AIThreadSafe(strategy = AIThreadSafe.Strategy.SYNCHRONIZED, note = "Thread-safe JDBC connection handling")
public class MetricQueryService {

    public record QueryResult(
            List<String> columns,
            List<List<String>> rows,
            long executionTimeMs,
            @Nullable String error
    ) {
        public String toJson() {
            StringBuilder sb = new StringBuilder();
            sb.append("{");
            sb.append("\"columns\":[").append(String.join(",", columns.stream().map(c -> "\"" + Json.escape(c) + "\"").toList())).append("],");
            sb.append("\"rows\":[");
            List<String> rowStrings = new ArrayList<>();
            for (List<String> row : rows) {
                rowStrings.add("[" + String.join(",", row.stream().map(v -> "\"" + Json.escape(v) + "\"").toList()) + "]");
            }
            sb.append(String.join(",", rowStrings));
            sb.append("],");
            sb.append("\"executionTimeMs\":").append(executionTimeMs);
            if (error != null) {
                sb.append(",\"error\":\"").append(Json.escape(error)).append("\"");
            }
            sb.append("}");
            return sb.toString();
        }
    }

    /** Longest a query may run. The dashboard has four request threads for everything it serves. */
    private static final int QUERY_TIMEOUT_SECONDS = 5;

    private final Connection connection;

    /**
     * Interrupts a query that overruns. sqlite-jdbc applies {@link Statement#setQueryTimeout} to
     * waiting for a lock only, so a query that is busy rather than blocked needs somebody else to
     * stop it. The thread starts with the first query.
     */
    private final ScheduledExecutorService watchdog = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "nanometer-query-watchdog");
        t.setDaemon(true);
        return t;
    });

    /**
     * @param connection a read-only connection. The caller is responsible for opening it read-only;
     *                   {@link #openReadOnly(String)} does that. Sharing the writer's connection
     *                   also breaks correctness independently of permissions: a JDBC connection is
     *                   not safe for concurrent use, and the flusher toggles auto-commit on it.
     */
    public MetricQueryService(Connection connection) {
        this.connection = connection;
    }

    /**
     * Opens a connection SQLite itself refuses writes on, so the read path cannot modify the
     * database whatever SQL reaches it. A separate connection is also what makes the WAL journal
     * mode the flusher sets actually useful: one writer concurrent with many readers requires
     * distinct connections.
     */
    public static Connection openReadOnly(String databasePath) throws SQLException {
        // A plain path, not a file: URI. In a URI "#" and "%" are syntax, so a directory whose name
        // contained either opened the wrong file or none.
        return DriverManager.getConnection("jdbc:sqlite:" + databasePath, readOnlyProperties());
    }

    private static Properties readOnlyProperties() {
        Properties props = new Properties();
        props.setProperty("open_mode", "1"); // SQLITE_OPEN_READONLY
        return props;
    }

    /**
     * Runs one read query, returning at most 200 rows and giving up after
     * {@value #QUERY_TIMEOUT_SECONDS} seconds. One at a time: the dashboard serves requests on
     * several threads and a JDBC connection is not safe for concurrent use.
     */
    public synchronized QueryResult executeQuery(String sql) {
        String trimmed = sql.trim();
        String upper = trimmed.toUpperCase(Locale.ROOT);

        // A prefix test is a friendly early error, not a security boundary. PRAGMA in particular
        // writes: journal_mode, user_version and writable_schema all mutate the database, the last
        // of them the schema itself. The boundary that actually holds is the read-only connection
        // this service is given, enforced by SQLite rather than by parsing intent from a string.
        if (!upper.startsWith("SELECT") && !upper.startsWith("EXPLAIN") && !upper.startsWith("WITH")) {
            return new QueryResult(List.of(), List.of(), 0,
                    "Only SELECT, WITH and EXPLAIN queries are accepted here.");
        }

        long start = System.currentTimeMillis();
        List<String> columns = new ArrayList<>();
        List<List<String>> rows = new ArrayList<>();

        AtomicBoolean overran = new AtomicBoolean();
        try (Statement stmt = connection.createStatement();
             Overrun ignored = stopAfterTimeout(stmt, overran)) {
            stmt.setMaxRows(200);
            stmt.setQueryTimeout(QUERY_TIMEOUT_SECONDS); // bounds waiting for a lock
            try (ResultSet rs = stmt.executeQuery(trimmed)) {
                ResultSetMetaData meta = rs.getMetaData();
                int colCount = meta.getColumnCount();
                for (int i = 1; i <= colCount; i++) {
                    columns.add(meta.getColumnLabel(i));
                }

                while (rs.next()) {
                    List<String> row = new ArrayList<>();
                    for (int i = 1; i <= colCount; i++) {
                        Object val = rs.getObject(i);
                        row.add(val != null ? val.toString() : "NULL");
                    }
                    rows.add(row);
                }
            }
            long duration = System.currentTimeMillis() - start;
            return new QueryResult(columns, rows, duration, null);
        } catch (Exception e) {
            long duration = System.currentTimeMillis() - start;
            return new QueryResult(List.of(), List.of(), duration, overran.get()
                    ? "Query stopped after " + QUERY_TIMEOUT_SECONDS + " s; narrow it, for example by start_timestamp"
                    : e.getMessage());
        }
    }

    /** Closing it calls the timeout off. */
    private interface Overrun extends AutoCloseable {
        @Override
        void close();
    }

    private Overrun stopAfterTimeout(Statement stmt, AtomicBoolean overran) {
        ScheduledFuture<?> pending = watchdog.schedule(() -> {
            overran.set(true);
            try {
                stmt.cancel();
            } catch (SQLException ignored) {
                // The statement finished in the meantime.
            }
        }, QUERY_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        return () -> pending.cancel(false);
    }

    public static String getTopSlowestQuery() {
        return "SELECT class_name, method_name, count(*) as calls, round(avg(duration_ns) / 1e6, 2) as avg_ms, round(max(duration_ns) / 1e6, 2) as max_ms FROM execution_metrics GROUP BY class_name, method_name ORDER BY avg_ms DESC LIMIT 10;";
    }

    public static String getExceptionBreakdownQuery() {
        return "SELECT exception_type, count(*) as error_count FROM execution_metrics WHERE exception_type != 'NONE' GROUP BY exception_type ORDER BY error_count DESC;";
    }

    public static String getThroughputTimelineQuery() {
        return "SELECT strftime('%Y-%m-%d %H:%M:%S', start_timestamp / 1000, 'unixepoch') as time_bucket, count(*) as call_count FROM execution_metrics GROUP BY time_bucket ORDER BY time_bucket DESC LIMIT 20;";
    }

    /** Closes the read-only connection this service owns. */
    public void close() {
        watchdog.shutdownNow();
        try {
            if (!connection.isClosed()) {
                connection.close();
            }
        } catch (SQLException ignored) {
            // Nothing useful to do while shutting down.
        }
    }
}
