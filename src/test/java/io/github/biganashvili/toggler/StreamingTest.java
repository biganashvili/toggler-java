package io.github.biganashvili.toggler;

import static io.github.biganashvili.toggler.Harness.OFF;
import static io.github.biganashvili.toggler.Harness.ON;
import static io.github.biganashvili.toggler.Harness.eventually;
import static io.github.biganashvili.toggler.Harness.sleep;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.openfeature.sdk.ProviderState;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class StreamingTest {
  private Harness h;

  @BeforeEach
  void start() throws Exception {
    h = new Harness();
    h.server.setFlags(OFF);
  }

  @AfterEach
  void stop() {
    h.close();
  }

  private void streaming() {
    h.make(b -> b.mode(Mode.STREAMING));
    assertEquals(ProviderState.READY, h.init());
  }

  @Test
  void isReadyFromTheStreamAndAppliesPushedChangesWithoutPolling() {
    streaming();
    assertFalse(h.value("new-checkout"));
    h.server.setFlags(ON);
    eventually(500, () -> assertEquals(List.of(List.of("new-checkout")), h.changed));
    assertTrue(h.value("new-checkout"));
    assertEquals(0, h.server.count("/sdk/v1/flags"));
  }

  @Test
  void reconnectsAfterADropWithLastEventId() {
    streaming();
    h.server.dropStreams();
    eventually(() -> assertEquals(2, h.server.count("/sdk/v1/stream")));
    List<String> ids = new ArrayList<>();
    synchronized (h.server.requests) {
      h.server.requests.forEach(r -> ids.add(r.lastEventId));
    }
    assertEquals(Arrays.asList(null, String.valueOf(h.server.version())), ids);
  }

  @Test
  void pollsAfterThreeFailedConnectionsAndTriesTheStreamAgainLater() {
    streaming();
    h.server.refuseStream = true;
    h.server.dropStreams();
    eventually(() -> assertEquals(4, h.server.count("/sdk/v1/stream"))); // the first, then three failures
    h.server.setFlags(ON);
    eventually(() -> assertTrue(h.value("new-checkout")));
    assertTrue(h.server.count("/sdk/v1/flags") > 0);
    h.server.refuseStream = false;
    eventually(1_000, () -> assertEquals(5, h.server.count("/sdk/v1/stream"))); // after streamRetry (400ms)
    sleep(50);
    long polls = h.server.count("/sdk/v1/flags");
    sleep(100);
    assertEquals(polls, h.server.count("/sdk/v1/flags")); // streaming again
  }

  @Test
  void reconnectsWhenTheStreamGoesQuietAndHeartbeatsKeepItOpen() {
    streaming();
    for (int i = 0; i < 4; i++) {
      sleep(100);
      h.server.ping();
    }
    assertEquals(1, h.server.count("/sdk/v1/stream")); // 400ms of heartbeats; streamIdle is 300ms
    eventually(1_000, () -> assertEquals(2, h.server.count("/sdk/v1/stream")));
  }

  @Test
  void reconnectsAfterASnapshotItCantReadKeepingTheLastOne() {
    streaming();
    h.server.send("event: snapshot\ndata: {not json\n\n");
    eventually(() -> assertEquals(2, h.server.count("/sdk/v1/stream")));
    assertFalse(h.value("new-checkout"));
    assertEquals(ProviderState.READY, h.client.getProviderState());
  }

  @Test
  void reportsErrorOnA401AndKeepsTheLastSnapshot() {
    h.server.setFlags(ON);
    streaming();
    h.server.answer = "unauthorized";
    h.server.dropStreams();
    eventually(() -> assertEquals(List.of("PROVIDER_READY", "PROVIDER_ERROR"), h.events()));
    assertTrue(h.value("new-checkout"));
  }

  @Test
  void isInErrorWhenNoSnapshotArrivesInTimeThenBecomesReady() throws Exception {
    h.server.down();
    h.make(b -> b.mode(Mode.STREAMING).requestTimeout(Duration.ofMillis(200)));
    assertEquals(ProviderState.ERROR, h.init());
    h.server.setFlags(ON);
    h.server.up();
    eventually(() -> assertEquals(List.of("PROVIDER_ERROR", "PROVIDER_READY"), h.events()));
    assertTrue(h.value("new-checkout"));
  }

  @Test
  void shutdownEndsAnOpenStreamPromptly() {
    streaming();
    long started = System.currentTimeMillis();
    h.provider.shutdown();
    assertTrue(System.currentTimeMillis() - started < 1_000);
  }
}
