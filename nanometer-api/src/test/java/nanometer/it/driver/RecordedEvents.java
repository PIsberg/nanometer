package nanometer.it.driver;

import java.lang.reflect.Method;
import java.util.List;

/**
 * Prints what the running agent has recorded, one line per span, for the test that forked this JVM.
 *
 * <p>Read reflectively because the agent classes arrive from the shaded uber-JAR that
 * {@code -javaagent} appends to the system class path, not from this module.
 */
final class RecordedEvents {

    private RecordedEvents() {
    }

    static void print() throws Exception {
        Object flusher = Class.forName("nanometer.Nanometer").getMethod("getDbFlusher").invoke(null);
        if (flusher == null) {
            throw new IllegalStateException("the agent instruments but stores nothing: no runtime was started");
        }
        flusher.getClass().getMethod("flushBatch").invoke(flusher);
        List<?> events = (List<?>) flusher.getClass().getMethod("recentEvents").invoke(flusher);

        for (Object event : events) {
            Class<?> type = event.getClass();
            System.out.println("EVENT"
                    + " class=" + value(type, event, "className")
                    + " method=" + value(type, event, "methodName")
                    + " traceId=" + value(type, event, "traceIdHex")
                    + " spanId=" + value(type, event, "currentSpanId")
                    + " parentSpanId=" + value(type, event, "parentSpanId")
                    + " exception=" + value(type, event, "exceptionType")
                    + " durationNs=" + value(type, event, "durationNs"));
        }
        System.out.println("EVENT_COUNT=" + events.size());
    }

    private static Object value(Class<?> type, Object event, String accessor) throws Exception {
        Method method = type.getMethod(accessor);
        return method.invoke(event);
    }
}
