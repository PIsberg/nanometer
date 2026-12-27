package nanometer.trace;

import org.jspecify.annotations.Nullable;
import se.deversity.vibetags.annotations.AIPublicAPI;
import se.deversity.vibetags.annotations.AIThreadSafe;

import java.util.concurrent.ThreadLocalRandom;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * W3C Trace Context propagator implementing standard traceparent parsing and span header injection.
 */
@AIPublicAPI(reason = "Public interface for W3C distributed tracing context")
@AIThreadSafe(strategy = AIThreadSafe.Strategy.THREAD_LOCAL, note = "Thread-isolated active trace context management")
public class W3CTraceContext {

    public static final String TRACEPARENT_HEADER = "traceparent";

    public record TraceSpan(
            long traceIdHigh,
            long traceIdLow,
            long spanId,
            long parentSpanId,
            boolean sampled
    ) {
        public String toTraceParent() {
            String traceIdHex = String.format("%016x%016x", traceIdHigh, traceIdLow);
            String spanIdHex = String.format("%016x", spanId);
            String flags = sampled ? "01" : "00";
            return "00-" + traceIdHex + "-" + spanIdHex + "-" + flags;
        }

        public String getTraceIdHex() {
            return String.format("%016x%016x", traceIdHigh, traceIdLow);
        }

        public String getSpanIdHex() {
            return String.format("%016x", spanId);
        }

        public String getParentSpanIdHex() {
            return String.format("%016x", parentSpanId);
        }
    }

    private static final ThreadLocal<@Nullable TraceSpan> CURRENT_SPAN = new ThreadLocal<>();

    public static @Nullable TraceSpan current() {
        return CURRENT_SPAN.get();
    }

    public static void set(@Nullable TraceSpan span) {
        if (span == null) {
            CURRENT_SPAN.remove();
        } else {
            CURRENT_SPAN.set(span);
        }
    }

    public static TraceSpan startRootSpan() {
        ThreadLocalRandom rnd = ThreadLocalRandom.current();
        long high = rnd.nextLong();
        long low = rnd.nextLong();
        if (high == 0 && low == 0) low = 1;
        long spanId = rnd.nextLong();
        if (spanId == 0) spanId = 1;

        TraceSpan span = new TraceSpan(high, low, spanId, 0, true);
        CURRENT_SPAN.set(span);
        return span;
    }

    public static TraceSpan startChildSpan(TraceSpan parent) {
        ThreadLocalRandom rnd = ThreadLocalRandom.current();
        long spanId = rnd.nextLong();
        if (spanId == 0) spanId = 1;

        TraceSpan child = new TraceSpan(parent.traceIdHigh(), parent.traceIdLow(), spanId, parent.spanId(), parent.sampled());
        CURRENT_SPAN.set(child);
        return child;
    }

    /** Lowercase only, as the spec requires; {@code Long.parseUnsignedLong} alone also takes "+" and "A-F". */
    private static final Pattern TRACEPARENT = Pattern.compile(
            "([0-9a-f]{2})-([0-9a-f]{16})([0-9a-f]{16})-([0-9a-f]{16})-([0-9a-f]{2})(-.*)?");

    private static final int FLAG_SAMPLED = 0x01;

    /**
     * Reads a {@code traceparent} header, or returns {@code null} if it is absent or malformed.
     * Versions above 00 are read by the fields version 00 defines, which is what the spec asks for;
     * they may carry more fields after those, and version 00 may not.
     */
    public static @Nullable TraceSpan parseTraceParent(@Nullable String header) {
        if (header == null) {
            return null;
        }
        Matcher fields = TRACEPARENT.matcher(header);
        if (!fields.matches()) {
            return null;
        }
        String version = fields.group(1);
        if ("ff".equals(version) || ("00".equals(version) && fields.group(6) != null)) {
            return null;
        }

        long traceHigh = Long.parseUnsignedLong(fields.group(2), 16);
        long traceLow = Long.parseUnsignedLong(fields.group(3), 16);
        long remoteSpanId = Long.parseUnsignedLong(fields.group(4), 16);
        // One bit of a flags byte. Comparing the byte with "01" read any other flag as "not sampled".
        boolean sampled = (Integer.parseInt(fields.group(5), 16) & FLAG_SAMPLED) != 0;

        if ((traceHigh == 0L && traceLow == 0L) || remoteSpanId == 0L) {
            return null; // all-zero ids are invalid per the spec
        }

        // The span id in an inbound traceparent identifies the CALLER. It becomes this side's
        // parent; work here gets a fresh span id. Returning it as our own spanId, as this method
        // used to, made a continued trace overwrite the caller's span instead of descending
        // from it.
        long localSpanId = ThreadLocalRandom.current().nextLong(1, Long.MAX_VALUE);
        return new TraceSpan(traceHigh, traceLow, localSpanId, remoteSpanId, sampled);
    }

    /**
     * Adopts an inbound {@code traceparent} as the current context, so spans opened on this thread
     * join the caller's trace. Returns the adopted span, or {@code null} if the header was absent or
     * malformed, in which case the caller should start a root span instead.
     */
    public static @Nullable TraceSpan adoptIncoming(@Nullable String traceParentHeader) {
        TraceSpan continued = parseTraceParent(traceParentHeader);
        if (continued != null) {
            CURRENT_SPAN.set(continued);
        }
        return continued;
    }

    /**
     * Maps the context set on this thread, possibly {@code null}, to the one an outbound call should
     * carry. Identity until a tracer that knows of deeper open spans registers itself.
     */
    private static volatile UnaryOperator<@Nullable TraceSpan> outgoingContext = UnaryOperator.identity();

    /** For the span recorder in the agent module, which this package cannot depend on. */
    public static void setOutgoingContext(UnaryOperator<@Nullable TraceSpan> resolver) {
        outgoingContext = resolver;
    }

    /**
     * The header value to attach to an outbound request, or {@code null} when this thread is not in
     * a trace. Names the innermost span open on this thread, including spans the agent opened, so
     * the receiving service descends from the method that made the call.
     */
    public static @Nullable String outgoingTraceParent() {
        TraceSpan outgoing = outgoingContext.apply(CURRENT_SPAN.get());
        return outgoing != null ? outgoing.toTraceParent() : null;
    }

    /** Clears the context for this thread. Pair with {@link #adoptIncoming} at a request boundary. */
    public static void clear() {
        CURRENT_SPAN.remove();
    }
}
