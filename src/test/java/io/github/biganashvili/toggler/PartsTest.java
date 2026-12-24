package io.github.biganashvili.toggler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.biganashvili.toggler.internal.Json;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** The provider's small parts: JSON, snapshots, server-sent events, backoff and usage counts. */
class PartsTest {
  @Test
  void readsAndWritesJson() {
    Object v = Json.parse(" {\"a\": [1, -2.5e3, true, null, \"x\\n\\u00e9\"], \"b\": {}} ");
    assertEquals(Map.of("a", List.of(new BigDecimal("1"), new BigDecimal("-2.5e3"), true), "b", Map.of()).keySet(), ((Map<?, ?>) v).keySet());
    assertEquals("{\"a\":[1,-2.5E+3,true,null,\"x\\né\"],\"b\":{}}", Json.write(v));
    for (String bad : new String[] {"", "{", "[1,]", "{\"a\" 1}", "01x", "\"\\q\"", "tru", "1 2"}) {
      assertThrows(IllegalArgumentException.class, () -> Json.parse(bad), bad);
    }
    assertThrows(IllegalArgumentException.class, () -> Json.parse("[".repeat(10_000)));
  }

  @Test
  void namesTheFlagsASnapshotChanged() {
    Snapshot a = Snapshot.parse("{\"version\":1,\"flags\":{\"same\":{\"type\":\"number\",\"value\":1},"
        + "\"changed\":{\"type\":\"boolean\",\"value\":true},\"gone\":{\"type\":\"string\",\"value\":\"x\"}}}", "");
    Snapshot b = Snapshot.parse("{\"version\":2,\"flags\":{\"same\":{\"type\":\"number\",\"value\":1.0},"
        + "\"changed\":{\"type\":\"boolean\",\"value\":false},\"added\":{\"type\":\"object\",\"value\":{}}}}", "");
    assertEquals(List.of("added", "changed", "gone"), Snapshot.changedKeys(a, b));
    assertEquals(List.of(), Snapshot.changedKeys(a, a));
    assertThrows(IllegalArgumentException.class, () -> Snapshot.parse("{\"flags\":{\"x\":{\"type\":\"boolean\"}}}", ""));
    assertThrows(IllegalArgumentException.class, () -> Snapshot.parse("{\"flags\":[]}", ""));
  }

  @Test
  void parsesServerSentEvents() throws IOException {
    String text = "event: snapshot\nid: 4\ndata: {\"a\":\r\ndata: 1}\r\n\r\n: ping\n\ndata:x\r\rdata: unfinished\n";
    try (SseReader r = new SseReader(new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8)))) {
      SseReader.Event e = r.next();
      assertEquals("snapshot", e.type);
      assertEquals("{\"a\":\n1}", e.data);
      assertTrue(r.next().ping);
      e = r.next();
      assertFalse(e.ping);
      assertEquals("", e.type);
      assertEquals("x", e.data);
      assertNull(r.next()); // the unfinished event is dropped
    }
  }

  @Test
  void backsOffExponentiallyWithJitter() {
    long[][] expected = {{1, 1, 2}, {2, 2, 4}, {3, 4, 8}, {6, 30, 60}, {8, 30, 60}, {50, 30, 60}};
    for (long[] row : expected) {
      for (int i = 0; i < 200; i++) {
        long d = Loop.backoff((int) row[0]);
        assertTrue(d >= row[1] * 1000 && d <= row[2] * 1000, row[0] + " failures: " + d);
      }
    }
  }

  @Test
  void countsUsagePerKeyInWindows() {
    Usage u = new Usage();
    u.count("a");
    u.count("a");
    u.count("b");
    Instant end = Instant.now().plusSeconds(1);
    Map<String, Object> r = u.take(end);
    assertEquals(Map.of("a", 2L, "b", 1L), r.get("flags"));
    assertEquals(end.toString(), r.get("window_end"));
    assertTrue(Instant.parse((String) r.get("window_start")).isBefore(end));
    assertNull(u.take(Instant.now())); // the next window starts empty
  }

  @Test
  void countsAtMostTenThousandKeysAWindow() {
    Usage u = new Usage();
    for (int i = 0; i < 10_500; i++) u.count("flag-" + i);
    u.count("flag-0");
    Map<?, ?> flags = (Map<?, ?>) u.take(Instant.now()).get("flags");
    assertEquals(10_000, flags.size());
    assertEquals(2L, flags.get("flag-0"));
    assertNull(flags.get("flag-10000"));
  }
}
