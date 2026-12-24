package io.github.biganashvili.toggler;

import static io.github.biganashvili.toggler.Harness.eventually;
import static io.github.biganashvili.toggler.Harness.sleep;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class UsageReportingTest {
  private static final String FLAGS = "{\"a\":{\"type\":\"boolean\",\"value\":true},\"b\":{\"type\":\"number\",\"value\":1}}";
  private Harness h;

  @BeforeEach
  void start() throws Exception {
    h = new Harness();
    h.server.setFlags(FLAGS);
  }

  @AfterEach
  void stop() {
    h.close();
  }

  private void evaluate(String... keys) {
    for (String k : keys) h.client.getBooleanValue(k, false);
  }

  /** The reports' flags, with counts as longs. */
  private List<Map<String, Long>> reports() {
    List<Map<String, Long>> out = new ArrayList<>();
    synchronized (h.server.usage) {
      for (Map<?, ?> r : h.server.usage) {
        out.add(((Map<?, ?>) r.get("flags")).entrySet().stream()
            .collect(Collectors.toMap(e -> (String) e.getKey(), e -> ((BigDecimal) e.getValue()).longValueExact())));
      }
    }
    return out;
  }

  @Test
  void reportsCountsPerFlagAndFlushesAtShutdown() {
    h.make();
    h.init();
    evaluate("a", "a", "b", "missing"); // b mismatches, but is counted; missing isn't
    h.provider.shutdown();
    assertEquals(List.of(Map.of("a", 2L, "b", 1L)), reports());
    Map<?, ?> r = h.server.usage.get(0);
    assertTrue(!Instant.parse((String) r.get("window_start")).isAfter(Instant.parse((String) r.get("window_end"))));
  }

  @Test
  void reportsEveryIntervalOneWindowAtATime() {
    Timings.usageInterval = 150;
    h.make();
    h.init();
    evaluate("a");
    eventually(() -> assertEquals(1, h.server.usage.size()));
    evaluate("b", "b");
    eventually(() -> assertEquals(2, h.server.usage.size()));
    assertEquals(List.of(Map.of("a", 1L), Map.of("b", 2L)), reports());
    assertEquals(h.server.usage.get(0).get("window_end"), h.server.usage.get(1).get("window_start"));
  }

  @Test
  void dropsAWindowWhoseReportFails() {
    Timings.usageInterval = 100;
    h.make();
    h.init();
    h.server.usageStatus = 500;
    evaluate("a", "a");
    sleep(160);
    h.server.usageStatus = 202;
    evaluate("b");
    h.provider.shutdown();
    assertEquals(List.of(Map.of("b", 1L)), reports());
  }

  @Test
  void sendsNothingWhenSwitchedOff() {
    h.make(b -> b.usageReporting(false));
    h.init();
    evaluate("a", "b");
    h.provider.shutdown();
    assertEquals(0, h.server.count("/sdk/v1/usage"));
  }
}
