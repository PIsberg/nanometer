package nanometer.agent;

import nanometer.buffer.MetricRingBuffer;
import nanometer.model.RelationalMetricEvent;
import nanometer.profiling.JfrProfileSampler;
import nanometer.sampling.AdaptiveSampler;
import nanometer.trace.W3CTraceContext;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.implementation.bind.annotation.Origin;
import net.bytebuddy.implementation.bind.annotation.RuntimeType;
import net.bytebuddy.implementation.bind.annotation.SuperCall;
import org.jspecify.annotations.Nullable;
import se.deversity.vibetags.annotations.AICore;
import se.deversity.vibetags.annotations.AIPerformance;
import se.deversity.vibetags.annotations.AIThreadSafe;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ThreadLocalRandom;

/**
 * High-performance bytecode interceptor attaching to method execution boundaries.
 *
 * <p>Two entry points share one implementation of the recording logic:
 * <ul>
 *   <li>{@link #onEnter} and {@link #onExit} are the {@link Advice} hooks the Java agent inlines
 *       into instrumented methods. Inlining generates no auxiliary classes, which is what lets the
 *       agent work on a JVM that forbids reflection-based class injection.</li>
 *   <li>{@link #intercept(Method, Callable)} is the delegation-based entry point, kept for
 *       programmatic use and for callers that wrap a method by hand.</li>
 * </ul>
 * Both funnel into {@link #enterSpan} and {@link #exitSpan}, so the span bookkeeping and the
 * sampling decision exist exactly once.
 */
@AICore(sensitivity = "High", note = "Hot-path bytecode interceptor tracking thread execution spans")
@AIThreadSafe(strategy = AIThreadSafe.Strategy.THREAD_LOCAL, note = "ThreadLocal span tracking with lock-free ring buffer dispatch")
public class AutoMetricInterceptor {

    private static final int INITIAL_STACK_DEPTH = 64;

    /** A call at least this long has its stack added to the flamegraph. */
    private static final long PROFILE_THRESHOLD_NS = 50_000_000L;

    /**
     * What {@link #enterSpan} returns when it opened nothing, telling {@link #exitSpan} to close
     * nothing. Zero because that is also what an advised method holds when the entry hook threw,
     * which a stack overflow in the host makes it do.
     */
    private static final long NOT_RECORDED = 0L;

    private static final String SELF = AutoMetricInterceptor.class.getName();

    /** Spans buffered for one trace before it stops being treated as a request. */
    private static final int MAX_PENDING_SPANS = 2048;

    /**
     * How long a trace may stay open before it stops being treated as a request.
     *
     * <p>Tail sampling buffers a trace until its root closes. That is right for request-shaped work
     * and wrong for a root that never returns: a service whose {@code main} or accept loop is
     * instrumented would buffer every span for the life of the process and show nothing at all.
     * Past this bound the trace degrades to per-span sampling and its spans flow immediately, so
     * the dashboard stays live at the cost of trace-level sampling for that one trace.
     */
    private static volatile long maxTraceBufferNanos = Long.getLong(
            "nanometer.trace.maxBufferNanos", 1_000_000_000L);

    /** Package-private so a test can exercise degradation without waiting a real second. */
    static void setMaxTraceBufferNanos(long nanos) {
        maxTraceBufferNanos = nanos;
    }

    static long getMaxTraceBufferNanos() {
        return maxTraceBufferNanos;
    }

    /** Traces that outgrew the request-shaped assumption, counted so the cost is visible. */
    private static final java.util.concurrent.atomic.LongAdder DEGRADED_TRACES =
            new java.util.concurrent.atomic.LongAdder();

    /** Number of traces that fell back to per-span sampling because they were too long or too big. */
    public static long getDegradedTraceCount() {
        return DEGRADED_TRACES.sum();
    }

    /**
     * Per-thread stack of open spans. Pre-sized and reused so a steady-state call allocates
     * nothing; it grows only for call graphs deeper than the current capacity.
     *
     * <p>Holding the caller's class and method name here is what lets an event carry its own call
     * edge. The aggregator previously rebuilt edges from a map of every span id ever seen, which
     * grew without bound for the lifetime of the process.
     */
    private static final class SpanStack {
        private long[] spanIds = new long[INITIAL_STACK_DEPTH];
        private String[] classNames = new String[INITIAL_STACK_DEPTH];
        private String[] methodNames = new String[INITIAL_STACK_DEPTH];

        /** Start reading of each frame, which is how an exit finds the frame it belongs to. */
        private long[] startNanos = new long[INITIAL_STACK_DEPTH];

        /** Time inside each frame already in the flamegraph through a callee's sample. */
        private long[] profiledNanos = new long[INITIAL_STACK_DEPTH];
        private int depth;

        private long traceIdHigh;
        private long traceIdLow;

        /**
         * Wall clock and monotonic reading taken once when the trace opens. Every span's start
         * timestamp derives from these, so a trace costs one currentTimeMillis rather than one per
         * span, and a child's timestamp stays consistent with its parent's.
         */
        private long rootWallMillis;
        private long rootNanos;

        /**
         * Spans of the current trace, held until the root closes so the keep-or-drop decision can be
         * made for the trace as a whole rather than per span.
         */
        private final List<RelationalMetricEvent> pending = new ArrayList<>();
        private boolean anyError;
        private long maxDurationNs;

        /**
         * Set when a trace stops looking like a request, by span count or by age. Its spans are
         * emitted as they complete under a per-span decision, because there is no root close to
         * wait for and holding them back would hide the telemetry entirely.
         */
        private boolean degraded;

        /** Caller's span id when this trace continues one from another process; 0 otherwise. */
        private long remoteParentSpanId;

        /** The context the trace was opened from, or {@code null} if it started here. */
        private W3CTraceContext.@Nullable TraceSpan inbound;

        void resetTrace() {
            inbound = null;
            remoteParentSpanId = 0L;
            pending.clear();
            anyError = false;
            maxDurationNs = 0L;
            degraded = false;
        }

        void push(long spanId, String className, String methodName, long start) {
            if (depth == spanIds.length) {
                int grown = spanIds.length * 2;
                classNames = Arrays.copyOf(classNames, grown);
                methodNames = Arrays.copyOf(methodNames, grown);
                startNanos = Arrays.copyOf(startNanos, grown);
                profiledNanos = Arrays.copyOf(profiledNanos, grown);
                spanIds = Arrays.copyOf(spanIds, grown);
            }
            spanIds[depth] = spanId;
            classNames[depth] = className;
            methodNames[depth] = methodName;
            startNanos[depth] = start;
            profiledNanos[depth] = 0L;
            depth++;
        }

        /**
         * Index of the innermost frame opened at {@code start}, or -1. Almost always the top one.
         * Frames above it lost their exit, for example to a stack overflow inside the exit hook;
         * popping one frame per exit regardless would leave the stack one too deep for good, and
         * every later request on this pooled thread would descend from a call that ended long ago.
         */
        int frameOpenedAt(long start) {
            int frame = depth - 1;
            while (frame >= 0 && startNanos[frame] != start) {
                frame--;
            }
            return frame;
        }
    }

    private static final ThreadLocal<SpanStack> SPANS = ThreadLocal.withInitial(SpanStack::new);

    private static volatile MetricRingBuffer buffer = MetricRingBuffer.createDefault();
    private static volatile AdaptiveSampler sampler = new AdaptiveSampler();
    private static volatile JfrProfileSampler profileSampler = new JfrProfileSampler();

    static {
        W3CTraceContext.setOutgoingContext(AutoMetricInterceptor::outgoingContext);
    }

    public static void setBuffer(MetricRingBuffer ringBuffer) {
        buffer = ringBuffer;
    }

    public static MetricRingBuffer getBuffer() {
        return buffer;
    }

    public static void setSampler(AdaptiveSampler adaptiveSampler) {
        sampler = adaptiveSampler;
    }

    public static AdaptiveSampler getSampler() {
        return sampler;
    }

    public static void setProfileSampler(JfrProfileSampler profiler) {
        profileSampler = profiler;
    }

    public static JfrProfileSampler getProfileSampler() {
        return profileSampler;
    }

    /**
     * Opens a span on the current thread and returns the monotonic start reading to hand back to
     * {@link #exitSpan}. Every call must be paired with exactly one {@code exitSpan}.
     *
     * <p>A class outside {@link AdaptiveSampler#isClassIncluded the sampler's packages} opens no
     * span, so its callees attach to the nearest recorded caller.
     */
    public static long enterSpan(String className, String methodName) {
        if (!sampler.isClassIncluded(className)) {
            return NOT_RECORDED;
        }
        SpanStack stack = SPANS.get();
        long startNanos = System.nanoTime();
        if (startNanos == NOT_RECORDED) {
            startNanos++;
        }

        long spanId = ThreadLocalRandom.current().nextLong(1, Long.MAX_VALUE);

        if (stack.depth == 0) {
            // Join an inbound distributed trace when one was adopted for this thread, so a trace
            // crosses the process boundary instead of restarting here.
            W3CTraceContext.TraceSpan inbound = W3CTraceContext.current();
            stack.inbound = inbound;
            if (inbound != null) {
                stack.traceIdHigh = inbound.traceIdHigh();
                stack.traceIdLow = inbound.traceIdLow();
                spanId = inbound.spanId();
                stack.remoteParentSpanId = inbound.parentSpanId();
            } else {
                ThreadLocalRandom rnd = ThreadLocalRandom.current();
                long high = rnd.nextLong();
                long low = rnd.nextLong();
                if (high == 0L && low == 0L) {
                    low = 1L;
                }
                stack.traceIdHigh = high;
                stack.traceIdLow = low;
                stack.remoteParentSpanId = 0L;
            }
            stack.rootWallMillis = System.currentTimeMillis();
            stack.rootNanos = startNanos;
        }

        stack.push(spanId, className, methodName, startNanos);
        return startNanos;
    }

    /**
     * The context for an outbound call made now: the innermost span open on this thread, unless the
     * application set a context of its own inside the trace, which is then the more specific one.
     */
    private static W3CTraceContext.@Nullable TraceSpan outgoingContext(W3CTraceContext.@Nullable TraceSpan set) {
        SpanStack stack = SPANS.get();
        if (stack.depth == 0) {
            SPANS.remove(); // get() created it, and this thread may never open a span
            return set;
        }
        if (set != null && set != stack.inbound) {
            return set;
        }
        int top = stack.depth - 1;
        return new W3CTraceContext.TraceSpan(stack.traceIdHigh, stack.traceIdLow, stack.spanIds[top],
                top > 0 ? stack.spanIds[top - 1] : stack.remoteParentSpanId,
                stack.inbound == null || stack.inbound.sampled());
    }

    /**
     * Closes the span opened by {@link #enterSpan} and records it if the sampler keeps it.
     *
     * @param thrown the throwable that left the method, or {@code null} if it returned normally
     */
    @AIPerformance(constraint = "Minimal execution overhead, atomic thread correlation")
    public static void exitSpan(String className, String methodName, long startNanos, @Nullable Throwable thrown) {
        if (startNanos == NOT_RECORDED) {
            return;
        }
        long durationNs = System.nanoTime() - startNanos;

        SpanStack stack = SPANS.get();
        int frame = stack.frameOpenedAt(startNanos);
        if (frame < 0) {
            // Unbalanced exit. Dropping this span is preferable to corrupting the stack for every
            // later call on this thread.
            if (stack.depth == 0) {
                SPANS.remove();
            }
            return;
        }

        long currentSpanId = stack.spanIds[frame];
        Arrays.fill(stack.classNames, frame, stack.depth, null);
        Arrays.fill(stack.methodNames, frame, stack.depth, null);
        stack.depth = frame;

        long parentSpanId = frame > 0 ? stack.spanIds[frame - 1] : stack.remoteParentSpanId;
        String parentClassName = frame > 0 ? stack.classNames[frame - 1] : RelationalMetricEvent.NO_PARENT;
        String parentMethodName = frame > 0 ? stack.methodNames[frame - 1] : RelationalMetricEvent.NO_PARENT;

        long traceIdHigh = stack.traceIdHigh;
        long traceIdLow = stack.traceIdLow;
        long startTimestamp = stack.rootWallMillis + (startNanos - stack.rootNanos) / 1_000_000L;

        String exceptionType = thrown == null
                ? RelationalMetricEvent.NO_EXCEPTION
                : thrown.getClass().getSimpleName();

        if (durationNs >= PROFILE_THRESHOLD_NS) {
            profile(durationNs - stack.profiledNanos[frame]);
            if (frame > 0) {
                stack.profiledNanos[frame - 1] += durationNs;
            }
        }

        RelationalMetricEvent event = new RelationalMetricEvent(
                traceIdHigh,
                traceIdLow,
                parentSpanId,
                currentSpanId,
                className,
                methodName,
                parentClassName,
                parentMethodName,
                durationNs,
                exceptionType,
                startTimestamp
        );

        stack.anyError |= !RelationalMetricEvent.NO_EXCEPTION.equals(exceptionType);
        if (durationNs > stack.maxDurationNs) {
            stack.maxDurationNs = durationNs;
        }

        // Tail sampling is a decision about a trace, so spans wait for their root to close, unless
        // this trace has stopped behaving like a request.
        if (stack.degraded) {
            if (sampler.shouldSample(durationNs, exceptionType)) {
                buffer.offer(event);
            }
        } else {
            stack.pending.add(event);
            boolean tooMany = stack.pending.size() >= MAX_PENDING_SPANS;
            boolean tooOld = (System.nanoTime() - stack.rootNanos) >= maxTraceBufferNanos;
            if (frame > 0 && (tooMany || tooOld)) {
                stack.degraded = true;
                DEGRADED_TRACES.increment();
                emitPending(stack);
            }
        }

        if (frame == 0) {
            if (!stack.degraded) {
                if (sampler.shouldSampleTrace(stack.maxDurationNs, stack.anyError)) {
                    emitPending(stack);
                } else {
                    stack.pending.clear();
                }
            }
            W3CTraceContext.TraceSpan inbound = stack.inbound;
            if (inbound != null && inbound == W3CTraceContext.current()) {
                // This root used the context's span id. A second root under the same request, such as
                // the handler after a filter, is a sibling and needs an id of its own.
                W3CTraceContext.set(new W3CTraceContext.TraceSpan(inbound.traceIdHigh(), inbound.traceIdLow(),
                        ThreadLocalRandom.current().nextLong(1, Long.MAX_VALUE), inbound.parentSpanId(),
                        inbound.sampled()));
            }
            stack.resetTrace();
            SPANS.remove();
        }
    }

    /**
     * Adds the current stack to the flamegraph.
     *
     * @param selfNs time not yet covered by a slow callee's own sample. A flamegraph adds a frame up
     *               from the samples below it, so giving each enclosing call its whole duration
     *               counted one slow leaf once per level.
     */
    private static void profile(long selfNs) {
        StackTraceElement[] trace = Thread.currentThread().getStackTrace();
        int own = 1; // Thread.getStackTrace itself
        while (own < trace.length && SELF.equals(trace[own].getClassName())) {
            own++;
        }
        profileSampler.recordStackTrace(Arrays.copyOfRange(trace, Math.min(own, trace.length), trace.length), selfNs);
    }

    private static void emitPending(SpanStack stack) {
        MetricRingBuffer target = buffer;
        for (int i = 0; i < stack.pending.size(); i++) {
            target.offer(stack.pending.get(i));
        }
        stack.pending.clear();
    }

    /**
     * {@link Advice} entry hook. The body is inlined into every instrumented method, so it must
     * not reference anything the instrumented class cannot see.
     */
    @Advice.OnMethodEnter(suppress = Throwable.class)
    public static long onEnter(@Advice.Origin("#t") String className,
                               @Advice.Origin("#m") String methodName) {
        return enterSpan(className, methodName);
    }

    /**
     * {@link Advice} exit hook, invoked for both normal and exceptional returns.
     */
    @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
    public static void onExit(@Advice.Origin("#t") String className,
                              @Advice.Origin("#m") String methodName,
                              @Advice.Enter long startNanos,
                              @Advice.Thrown @Nullable Throwable thrown) {
        exitSpan(className, methodName, startNanos, thrown);
    }

    @RuntimeType
    @AIPerformance(constraint = "Minimal execution overhead, atomic thread correlation")
    public static @Nullable Object intercept(@Origin Method method, @SuperCall Callable<?> callable) throws Throwable {
        String className = method.getDeclaringClass().getName();
        String methodName = method.getName();
        long startNanos = enterSpan(className, methodName);
        Throwable thrown = null;

        try {
            return callable.call();
        } catch (Throwable t) {
            thrown = t;
            throw t;
        } finally {
            exitSpan(className, methodName, startNanos, thrown);
        }
    }
}
