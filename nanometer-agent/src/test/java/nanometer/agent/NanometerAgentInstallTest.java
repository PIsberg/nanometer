package nanometer.agent;

import nanometer.buffer.MetricRingBuffer;
import nanometer.graph.GraphMetricAggregator;
import nanometer.model.RelationalMetricEvent;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.instrument.Instrumentation;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Drives the agent against real classes in this JVM. The rest of the module's suite hands it a proxy
 * Instrumentation that loads nothing, so which types get matched was never exercised.
 */
public class NanometerAgentInstallTest {

    private final Instrumentation inst = ByteBuddyAgent.install();
    private MetricRingBuffer buffer;

    @BeforeEach
    public void freshBuffer() {
        buffer = new MetricRingBuffer(64);
        AutoMetricInterceptor.setBuffer(buffer);
    }

    private List<String> recorded() {
        return buffer.drainAll().stream().map(e -> e.className() + "." + e.methodName()).toList();
    }

    @Test
    public void installingTheSamePackageTwiceRecordsEachCallOnce() {
        // -javaagent plus Nanometer.install, or install after shutdown, both end up here.
        NanometerAgent.install("com.example.twice", inst);
        NanometerAgent.install("com.example.twice", inst);

        new com.example.twice.Target().call();

        assertEquals(List.of("com.example.twice.Target.call"), recorded());
    }

    @Test
    public void aNeighbouringPackageThatSharesThePrefixIsLeftAlone() {
        NanometerAgent.install("com.example.probe", inst);

        new com.example.probe.Target().call();
        new com.example.probes.Neighbour().call();

        assertEquals(List.of("com.example.probe.Target.call"), recorded(),
                "com.example.probes is a different package, not part of com.example.probe");
    }

    @Test
    public void anExcludedSubpackageIsLeftAlone() {
        System.setProperty("nanometer.agent.exclude", "com.example.skipping.hot");
        try {
            NanometerAgent.install("com.example.skipping", inst);
        } finally {
            System.clearProperty("nanometer.agent.exclude");
        }

        new com.example.skipping.Target().call();
        new com.example.skipping.hot.Hot().call();

        assertEquals(List.of("com.example.skipping.Target.call"), recorded());
    }

    @Test
    public void theAgentNeverInstrumentsItself() {
        // AgentBuilder.ignore replaces the previous matcher, so chaining the user's exclusions after
        // the built-in ones discarded the built-in ones.
        NanometerAgent.install("nanometer.graph", inst);

        new GraphMetricAggregator().processEvent(new RelationalMetricEvent(
                1L, 0L, 1L, "Svc", "call", 1L, "NONE", 1L));

        assertEquals(List.of(), recorded(),
                "an instrumented aggregator records a span for every span it aggregates");
    }

    @Test
    public void uninstallingRestoresTheOriginalMethod() {
        NanometerAgent.install("com.example.gone", inst);
        new com.example.gone.Target().call();
        assertEquals(1, recorded().size());

        NanometerAgent.uninstall("com.example.gone");
        new com.example.gone.Target().call();
        assertEquals(List.of(), recorded(), "a stopped profiler must stop costing something");

        NanometerAgent.install("com.example.gone", inst);
        new com.example.gone.Target().call();
        assertEquals(1, recorded().size(), "and it can be started again");
    }

    @Test
    public void overlappingInstallationsStillRecordEachCallOnce() {
        NanometerAgent.install("com.example.nested.inner", inst);
        NanometerAgent.install("com.example.nested", inst);
        new com.example.nested.inner.Target().call();
        assertEquals(1, recorded().size());

        // The narrower installation is still wanted after the wider one ends.
        NanometerAgent.uninstall("com.example.nested");
        new com.example.nested.inner.Target().call();
        assertEquals(1, recorded().size());
    }

    @Test
    public void aClassLoadedBeforeInstallationIsInstrumentedToo() {
        com.example.already.Target loadedEarly = new com.example.already.Target();
        loadedEarly.call();
        assertEquals(List.of(), recorded());

        NanometerAgent.install("com.example.already", inst);
        loadedEarly.call();

        assertEquals(List.of("com.example.already.Target.call"), recorded(),
                "Nanometer.install runs inside an application that has started");
    }
}
