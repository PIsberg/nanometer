package nanometer.anomaly;

import nanometer.graph.GraphMetricAggregator;
import nanometer.graph.GraphMetricAggregator.EdgeKey;
import nanometer.graph.GraphMetricAggregator.EdgeStats;
import nanometer.graph.GraphMetricAggregator.NodeKey;
import nanometer.graph.GraphMetricAggregator.NodeStats;
import nanometer.json.Json;
import se.deversity.vibetags.annotations.AIPublicAPI;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Automated Root Cause Analysis (RCA) engine inspecting DAG failure cascades and latency bottlenecks.
 *
 * <p>An exception is recorded on every span it leaves, so a failure three calls deep marks four
 * methods as failing. A method is a root cause only for the failures its callees do not account for;
 * the callers it dragged down are its blast radius.
 */
@AIPublicAPI(reason = "Root Cause Analysis (RCA) inference API")
public class RootCauseAnalyzer {

    /** Class name the aggregator gives exception nodes. */
    private static final String EXCEPTION_NODE = "Exception";

    /** Callers named in a blast radius before the rest are only counted. */
    private static final int MAX_NAMED_CALLERS = 10;

    /**
     * @param errorCount failures of this type that started in {@code failingComponent}, excluding
     *                   those it only passed on
     */
    public record RootCauseFinding(
            String failingComponent,
            String exceptionType,
            long errorCount,
            String blastRadius,
            String suggestedFix
    ) {
        public String toJson() {
            return String.format(
                    Locale.US,
                    "{\"component\":\"%s\",\"exception\":\"%s\",\"errors\":%d,\"blastRadius\":\"%s\",\"suggestedFix\":\"%s\"}",
                    Json.escape(failingComponent),
                    Json.escape(exceptionType),
                    errorCount,
                    Json.escape(blastRadius),
                    Json.escape(suggestedFix)
            );
        }
    }

    /** Root causes, most failures first. */
    public static List<RootCauseFinding> analyze(GraphMetricAggregator aggregator) {
        Map<NodeKey, Map<String, Long>> thrown = new HashMap<>();
        Map<NodeKey, Map<NodeKey, Long>> failedCalls = new HashMap<>();
        Map<NodeKey, Set<NodeKey>> callers = new HashMap<>();

        for (Map.Entry<EdgeKey, EdgeStats> entry : aggregator.getEdgeMetrics().entrySet()) {
            long errors = entry.getValue().errorCount.sum();
            if (errors == 0) {
                continue;
            }
            NodeKey source = entry.getKey().source();
            NodeKey target = entry.getKey().target();
            if (EXCEPTION_NODE.equals(target.className())) {
                thrown.computeIfAbsent(source, k -> new HashMap<>()).put(target.methodName(), errors);
            } else {
                failedCalls.computeIfAbsent(source, k -> new HashMap<>()).put(target, errors);
                callers.computeIfAbsent(target, k -> new LinkedHashSet<>()).add(source);
            }
        }

        List<RootCauseFinding> findings = new ArrayList<>();
        thrown.forEach((method, byType) -> {
            Map<NodeKey, Long> callees = failedCalls.getOrDefault(method, Map.of());
            long failures = byType.values().stream().mapToLong(Long::longValue).sum();
            long passedOn = callees.values().stream().mapToLong(Long::longValue).sum();
            long originated = failures - passedOn;
            if (originated <= 0) {
                return;
            }
            String blastRadius = describeBlastRadius(method, callers, aggregator.getNodeMetrics());
            for (Map.Entry<String, Long> own : ownFailures(byType, callees, thrown)) {
                long count = Math.min(own.getValue(), originated);
                if (count <= 0) {
                    break;
                }
                originated -= count;
                findings.add(new RootCauseFinding(method.toString(), own.getKey(), count,
                        blastRadius, suggestFix(method.toString(), own.getKey())));
            }
        });
        findings.sort(Comparator.comparingLong(RootCauseFinding::errorCount).reversed()
                .thenComparing(RootCauseFinding::failingComponent)
                .thenComparing(RootCauseFinding::exceptionType));
        return findings;
    }

    /**
     * Failures per exception type that no callee threw with the same type, most first. The types
     * only decide how the originated total is attributed: a caller that wraps an exception looks
     * like the source of the wrapper until the total says otherwise.
     */
    private static List<Map.Entry<String, Long>> ownFailures(Map<String, Long> byType,
                                                             Map<NodeKey, Long> callees,
                                                             Map<NodeKey, Map<String, Long>> thrown) {
        Map<String, Long> own = new HashMap<>(byType);
        callees.forEach((callee, failedCalls) ->
                thrown.getOrDefault(callee, Map.of()).forEach((type, count) ->
                        own.computeIfPresent(type, (t, left) -> left - Math.min(count, failedCalls))));
        return own.entrySet().stream()
                .sorted(Map.Entry.<String, Long>comparingByValue().reversed()
                        .thenComparing(Map.Entry.comparingByKey()))
                .toList();
    }

    /** Walks up from the failing method through every caller that failed as well. */
    private static String describeBlastRadius(NodeKey origin, Map<NodeKey, Set<NodeKey>> callers,
                                              Map<NodeKey, NodeStats> nodes) {
        Set<NodeKey> affected = new LinkedHashSet<>();
        ArrayDeque<NodeKey> open = new ArrayDeque<>(List.of(origin));
        while (!open.isEmpty()) {
            for (NodeKey caller : callers.getOrDefault(open.remove(), Set.of())) {
                NodeStats stats = nodes.get(caller);
                boolean failedToo = stats != null && stats.errorCount.sum() > 0;
                if (failedToo && !caller.equals(origin) && affected.add(caller)) {
                    open.add(caller);
                }
            }
        }
        if (affected.isEmpty()) {
            return "No instrumented caller failed because of it";
        }
        String named = String.join(", ", affected.stream().limit(MAX_NAMED_CALLERS).map(NodeKey::toString).toList());
        int unnamed = affected.size() - MAX_NAMED_CALLERS;
        return "Also failed: " + named + (unnamed > 0 ? " and " + unnamed + " more" : "");
    }

    /** General advice by kind of exception; it knows nothing about the host application. */
    private static String suggestFix(String method, String exceptionType) {
        String type = exceptionType.toLowerCase(Locale.ROOT);
        if (containsAny(type, "timeout", "connect", "socket", "http", "sql", "ioexception")) {
            return "A dependency of " + method + " was slow or unreachable: check it first, then the timeout, "
                    + "retry and circuit breaker around the call.";
        }
        if (containsAny(type, "nullpointer")) {
            return "Find which value was null in " + method + " and reject it where it enters.";
        }
        if (containsAny(type, "illegalargument", "numberformat", "indexoutofbounds", "classcast", "arithmetic")) {
            return method + " was given a value it does not accept: validate it in the caller.";
        }
        if (containsAny(type, "illegalstate", "concurrent", "unsupportedoperation")) {
            return method + " was called at a time it does not allow: check the order of calls and whether "
                    + "threads share the object.";
        }
        if (containsAny(type, "security", "accessdenied", "auth")) {
            return "Check the caller's permissions and credentials before " + method + ".";
        }
        if (containsAny(type, "outofmemory", "stackoverflow")) {
            return "Take a heap or thread dump around " + method + "; the method that failed may only be where "
                    + "the resource ran out.";
        }
        return "Open a failing trace of " + method + " and handle or prevent " + exceptionType + " there.";
    }

    private static boolean containsAny(String text, String... parts) {
        for (String part : parts) {
            if (text.contains(part)) {
                return true;
            }
        }
        return false;
    }

    public static String generateMarkdownDiagnosis(GraphMetricAggregator aggregator) {
        List<RootCauseFinding> findings = analyze(aggregator);
        if (findings.isEmpty()) {
            return "### ✅ Root Cause Analysis\nNo runtime exceptions or failure cascades detected across all active spans.";
        }

        StringBuilder sb = new StringBuilder();
        sb.append("### 🚨 Automated Root Cause Diagnosis\n\n");
        sb.append("| Originating Component | Exception Type | Failures | Blast Radius | Recommended Remediation |\n");
        sb.append("| :--- | :--- | :--- | :--- | :--- |\n");
        for (RootCauseFinding f : findings) {
            sb.append(String.format(Locale.US, "| `%s` | `%s` | **%d** | %s | %s |\n",
                    f.failingComponent(), f.exceptionType(), f.errorCount(), f.blastRadius(), f.suggestedFix()));
        }
        return sb.toString();
    }
}
