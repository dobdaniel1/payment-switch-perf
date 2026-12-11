package io.github.dobdaniel1.perf;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

/** Checks the JMeter dashboard statistics against the service level objectives in pom.xml. */
class SloIT {

    static final List<String> FLOWS = List.of(
            "POST purchase approved",
            "POST purchase declined",
            "POST refund",
            "POST reversal",
            "POST duplicate",
            "GET transaction");

    // Each card transaction starts with exactly one of these.
    static final List<String> AUTHORIZATIONS =
            List.of("POST purchase approved", "POST purchase declined", "POST refund");

    static JsonNode stats;

    @BeforeAll
    static void loadStatistics() throws IOException {
        Path reports = Path.of(System.getProperty("reportsDir", "target/jmeter/reports"));
        try (Stream<Path> files = Files.walk(reports)) {
            Path file = files.filter(p -> p.endsWith("statistics.json"))
                    .findFirst()
                    .orElseThrow(() -> new IllegalStateException("No statistics.json under " + reports));
            stats = new ObjectMapper().readTree(file.toFile());
        }
    }

    @Test
    @DisplayName("Check that every transaction flow in the mix ran at least once")
    void everyFlowRan() {
        assertAll(FLOWS.stream().map(flow -> () ->
                assertTrue(stats.has(flow) && stats.get(flow).get("sampleCount").asLong() > 0,
                        flow + " has no samples")));
    }

    @Test
    @DisplayName("Check that each flow's error rate is within its budget")
    void errorRateWithinBudget() {
        double max = Double.parseDouble(System.getProperty("errorPct", "0"));
        Stream<Executable> checks = FLOWS.stream().filter(stats::has).map(flow -> () -> {
            JsonNode row = stats.get(flow);
            assertTrue(row.get("errorPct").asDouble() <= max,
                    "%s: %d of %d failed (%.2f%%), budget %.2f%%".formatted(flow,
                            row.get("errorCount").asLong(), row.get("sampleCount").asLong(),
                            row.get("errorPct").asDouble(), max));
        });
        assertAll(checks);
    }

    @Test
    @DisplayName("Check that each flow's p50, p95 and p99 latency are within objectives")
    void latencyWithinObjectives() {
        double p50 = Double.parseDouble(System.getProperty("p50Ms", "25"));
        double p95 = Double.parseDouble(System.getProperty("p95Ms", "250"));
        double p99 = Double.parseDouble(System.getProperty("p99Ms", "1000"));
        Stream<Executable> checks = FLOWS.stream().filter(stats::has).flatMap(flow -> {
            JsonNode row = stats.get(flow);
            double actual50 = row.get("medianResTime").asDouble();
            // The dashboard reports the 90th, 95th and 99th percentiles as pct1, pct2 and pct3.
            double actual95 = row.get("pct2ResTime").asDouble();
            double actual99 = row.get("pct3ResTime").asDouble();
            return Stream.of(
                    () -> assertTrue(actual50 <= p50, "%s p50 %.0f ms > %.0f ms".formatted(flow, actual50, p50)),
                    () -> assertTrue(actual95 <= p95, "%s p95 %.0f ms > %.0f ms".formatted(flow, actual95, p95)),
                    () -> assertTrue(actual99 <= p99, "%s p99 %.0f ms > %.0f ms".formatted(flow, actual99, p99)));
        });
        assertAll(checks);
    }

    @Test
    @DisplayName("Check that the run sustained the target throughput")
    void sustainedTargetThroughput() {
        double target = Double.parseDouble(System.getProperty("tps", "5"));
        double ratio = Double.parseDouble(System.getProperty("minTpsRatio", "0.9"));
        double actual = AUTHORIZATIONS.stream()
                .filter(stats::has)
                .mapToDouble(flow -> stats.get(flow).get("throughput").asDouble())
                .sum();
        assertTrue(actual >= target * ratio,
                "%.1f transactions/s, needed %.1f (%.0f%% of %.0f)".formatted(
                        actual, target * ratio, ratio * 100, target));
    }

    @Test
    @DisplayName("Check that no setup or teardown request failed")
    void noSetupFailures() {
        assertEquals(0, stats.get("Total").get("errorCount").asLong()
                        - FLOWS.stream().filter(stats::has)
                                .mapToLong(f -> stats.get(f).get("errorCount").asLong()).sum(),
                "setup or teardown requests failed; see the JMeter log");
    }
}
