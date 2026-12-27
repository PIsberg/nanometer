package nanometer.anomaly;

import nanometer.graph.GraphMetricAggregator;
import nanometer.model.RelationalMetricEvent;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

public class RootCauseAnalyzerTest {

    @Test
    public void testAnalyzeRootCauses() {
        GraphMetricAggregator aggregator = new GraphMetricAggregator();

        // Happy path: no findings
        List<RootCauseAnalyzer.RootCauseFinding> empty = RootCauseAnalyzer.analyze(aggregator);
        assertTrue(empty.isEmpty());
        String cleanMd = RootCauseAnalyzer.generateMarkdownDiagnosis(aggregator);
        assertTrue(cleanMd.contains("No runtime exceptions"));

        // Error path: placeOrder -> PaymentClient -> IllegalStateException
        aggregator.processEvent(new RelationalMetricEvent(
                1, 0, 1, "OrderService", "placeOrder", 20_000_000L, "NONE", System.currentTimeMillis()
        ));
        aggregator.processEvent(new RelationalMetricEvent(
                1, 1, 2, "PaymentClient", "charge", 10_000_000L, "IllegalStateException", System.currentTimeMillis()
        ));

        List<RootCauseAnalyzer.RootCauseFinding> findings = RootCauseAnalyzer.analyze(aggregator);
        assertFalse(findings.isEmpty());
        assertEquals("PaymentClient.charge", findings.get(0).failingComponent());
        assertEquals("IllegalStateException", findings.get(0).exceptionType());
        assertTrue(findings.get(0).toJson().contains("PaymentClient.charge"));

        String md = RootCauseAnalyzer.generateMarkdownDiagnosis(aggregator);
        assertTrue(md.contains("PaymentClient.charge"));
        assertTrue(md.contains("IllegalStateException"));
        assertTrue(md.contains(findings.get(0).suggestedFix()), md);

        RootCauseAnalyzer analyzer = new RootCauseAnalyzer();
        assertNotNull(analyzer);
    }

    private static RelationalMetricEvent span(String type, String method, String parentType,
                                              String parentMethod, String exception) {
        return new RelationalMetricEvent(0L, 1L, 0L, 1L, type, method, parentType, parentMethod,
                1_000_000L, exception, System.currentTimeMillis());
    }

    @Test
    public void aCascadeNamesTheMethodThatFailedNotEveryCallerItPassedThrough() {
        GraphMetricAggregator aggregator = new GraphMetricAggregator();
        // Repo.load fails; the failure is wrapped by the service and leaves through the controller.
        aggregator.processEvent(span("Repo", "load", "Service", "handle", "SQLException"));
        aggregator.processEvent(span("Service", "handle", "Controller", "get", "ServiceException"));
        aggregator.processEvent(span("Controller", "get", "", "", "ServiceException"));

        List<RootCauseAnalyzer.RootCauseFinding> findings = RootCauseAnalyzer.analyze(aggregator);

        assertEquals(List.of("Repo.load"),
                findings.stream().map(RootCauseAnalyzer.RootCauseFinding::failingComponent).toList(),
                "the callers only passed the failure on, so naming them hides the cause");
        assertTrue(findings.get(0).blastRadius().contains("Service.handle")
                        && findings.get(0).blastRadius().contains("Controller.get"),
                "the callers belong in the blast radius, was: " + findings.get(0).blastRadius());
    }

    @Test
    public void aCallerWithFailuresOfItsOwnIsStillReported() {
        GraphMetricAggregator aggregator = new GraphMetricAggregator();
        aggregator.processEvent(span("Repo", "load", "Service", "handle", "SQLException"));
        aggregator.processEvent(span("Service", "handle", "", "", "SQLException"));
        // Two more failures that no callee contributed to.
        aggregator.processEvent(span("Service", "handle", "", "", "IllegalStateException"));
        aggregator.processEvent(span("Service", "handle", "", "", "IllegalStateException"));

        List<String> components = RootCauseAnalyzer.analyze(aggregator).stream()
                .map(RootCauseAnalyzer.RootCauseFinding::failingComponent).toList();

        assertTrue(components.contains("Repo.load"), "was: " + components);
        assertTrue(components.contains("Service.handle"), "was: " + components);
    }

    @Test
    public void adviceDoesNotAssumeTheHostIsTheDemoShop() {
        GraphMetricAggregator aggregator = new GraphMetricAggregator();
        aggregator.processEvent(span("Parser", "parse", "", "", "IllegalArgumentException"));
        aggregator.processEvent(span("Pool", "borrow", "", "", "IllegalStateException"));

        for (RootCauseAnalyzer.RootCauseFinding finding : RootCauseAnalyzer.analyze(aggregator)) {
            String fix = finding.suggestedFix().toLowerCase(java.util.Locale.ROOT);
            assertFalse(fix.contains("payment") || fix.contains("card") || fix.contains("stock")
                    || fix.contains("inventory"), "advice from the example app leaked out: " + fix);
        }
    }
}
