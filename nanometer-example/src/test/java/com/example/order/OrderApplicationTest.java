package com.example.order;

import nanometer.Nanometer;
import nanometer.graph.GraphMetricAggregator;
import nanometer.graph.GraphMetricAggregator.EdgeKey;
import nanometer.graph.GraphMetricAggregator.NodeKey;
import nanometer.storage.MetricDatabaseFlusher;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The topology the example is there to show, as the agent recorded it. This used to feed the
 * aggregator events by hand when it was empty and to ignore a dashboard that did not answer.
 */
public class OrderApplicationTest {

    @TempDir
    static Path dir;

    @BeforeAll
    public static void setup() {
        Nanometer.shutdown();
        System.setProperty("nanometer.db.path", dir.resolve("metrics.db").toString());
        // This class is in the instrumented package as well. Its test method would be the root of
        // one trace, and the spans of a trace are held back until its root returns.
        System.setProperty("nanometer.agent.exclude", OrderApplicationTest.class.getName());
        Nanometer.install("com.example");
        Nanometer.startVisualizer(0);
    }

    @AfterAll
    public static void teardown() {
        Nanometer.shutdown();
        System.clearProperty("nanometer.db.path");
        System.clearProperty("nanometer.agent.exclude");
    }

    private static NodeKey node(Class<?> type, String method) {
        return new NodeKey(type.getName(), method);
    }

    @Test
    public void testOrderServiceTelemetryFlowAndTopologyInference() throws Exception {
        OrderService service = new OrderService();
        assertEquals("ORDER_PLACED_cust_101_item_laptop", service.placeOrder("cust_101", "item_laptop", 1299.0));
        assertThrows(IllegalArgumentException.class, () -> service.placeOrder("cust_102", "out-of-stock", 50.0));
        assertThrows(SecurityException.class, () -> service.placeOrder("fraud", "item_phone", 999.0));

        MetricDatabaseFlusher flusher = Nanometer.getDbFlusher();
        GraphMetricAggregator graph = Nanometer.getGraphAggregator();
        assertNotNull(flusher);
        assertNotNull(graph);
        flusher.flushBatch();

        NodeKey placeOrder = node(OrderService.class, "placeOrder");
        NodeKey reserveStock = node(InventoryService.class, "reserveStock");
        NodeKey charge = node(PaymentClient.class, "chargeCreditCard");
        assertEquals(3, graph.getNodeMetrics().get(placeOrder).callCount.sum());
        assertEquals(3, graph.getEdgeMetrics().get(new EdgeKey(placeOrder, reserveStock)).callCount.sum());
        assertEquals(2, graph.getEdgeMetrics().get(new EdgeKey(placeOrder, charge)).callCount.sum(),
                "the order that was out of stock is never charged");
        assertTrue(graph.getEdgeMetrics().containsKey(
                new EdgeKey(charge, new NodeKey("Exception", "SecurityException"))));

        String dashboard = Nanometer.getVisualizerUrl();
        assertNotNull(dashboard);
        HttpResponse<String> response = HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create(dashboard.replace("/?", "/api/graph?"))).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode());
        assertTrue(response.body().contains("PaymentClient.chargeCreditCard"), response.body());
    }
}
