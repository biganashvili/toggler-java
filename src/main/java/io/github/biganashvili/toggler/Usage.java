package io.github.biganashvili.toggler;

import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Counts evaluations per flag key for the current window (SPEC §7.2.7). A failed report drops its
 * window: counts are never retried and never pile up, so a server that is away costs no memory.
 */
final class Usage {
  private Map<String, long[]> counts = new HashMap<>();
  private Instant start = Instant.now();

  /** Adds one evaluation of key. Once the window holds MAX_USAGE_KEYS keys, other keys go uncounted. */
  synchronized void count(String key) {
    long[] n = counts.get(key);
    if (n != null) {
      n[0]++;
    } else if (counts.size() < Timings.MAX_USAGE_KEYS) {
      counts.put(key, new long[] {1});
    }
  }

  /**
   * Ends the window at now and starts the next. It returns the POST /sdk/v1/usage body (SPEC §4.3)
   * as a map, or null if nothing was counted.
   */
  synchronized Map<String, Object> take(Instant now) {
    Instant begun = start;
    Map<String, long[]> taken = counts;
    start = now;
    if (taken.isEmpty()) return null;
    counts = new HashMap<>();
    Map<String, Long> flags = new LinkedHashMap<>();
    taken.forEach((k, n) -> flags.put(k, n[0]));
    Map<String, Object> report = new LinkedHashMap<>();
    report.put("window_start", begun.toString());
    report.put("window_end", now.toString());
    report.put("flags", flags);
    return report;
  }
}
