package io.github.biganashvili.toggler;

import static io.github.biganashvili.toggler.Harness.OFF;
import static io.github.biganashvili.toggler.Harness.ON;
import static io.github.biganashvili.toggler.Harness.eventually;
import static io.github.biganashvili.toggler.Harness.sleep;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.openfeature.sdk.ErrorCode;
import dev.openfeature.sdk.ProviderState;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PollingTest {
  private Harness h;

  @BeforeEach
  void start() throws Exception {
    h = new Harness();
  }

  @AfterEach
  void stop() {
    h.close();
  }

  @Test
  void isReadyOnceTheFirstSnapshotArrives() {
    h.server.setFlags(ON);
    h.make();
    assertEquals(ProviderState.READY, h.init());
    assertTrue(h.value("new-checkout"));
    eventually(() -> assertEquals(List.of("PROVIDER_READY"), h.events()));
  }

  @Test
  void isInErrorWhenTheServerIsAwayThenBecomesReadyByItself() throws Exception {
    h.server.down();
    h.make();
    assertEquals(ProviderState.ERROR, h.init());
    assertEquals(ErrorCode.PROVIDER_NOT_READY, h.client.getBooleanDetails("new-checkout", false).getErrorCode());
    h.server.setFlags(ON);
    h.server.up();
    eventually(() -> assertEquals(List.of("PROVIDER_ERROR", "PROVIDER_READY"), h.events()));
    assertEquals(ProviderState.READY, h.client.getProviderState());
    assertTrue(h.value("new-checkout"));
  }

  @Test
  void givesUpWaitingAfterTheRequestTimeoutWhenTheServerHangs() {
    h.server.answer = "hang";
    h.make(b -> b.requestTimeout(Duration.ofMillis(200)));
    long started = System.currentTimeMillis();
    assertEquals(ProviderState.ERROR, h.init());
    assertTrue(System.currentTimeMillis() - started < 1_500);
  }

  @Test
  void isReadyAtOnceFromABootstrapWithNoServer() {
    h.server.down();
    h.make(b -> b.bootstrap("{\"version\":1,\"flags\":" + ON + "}"));
    assertEquals(ProviderState.READY, h.init());
    assertTrue(h.value("new-checkout"));
  }

  @Test
  void isReadyAtOnceFromABootstrapFileWithNoServer(@TempDir Path dir) throws Exception {
    h.server.down();
    Path file = dir.resolve("flags.json");
    Files.writeString(file, "{\"version\":1,\"flags\":" + ON + "}");
    h.make(b -> b.bootstrapFile(file));
    assertEquals(ProviderState.READY, h.init());
    assertTrue(h.value("new-checkout"));
  }

  @Test
  void ignoresABootstrapItCantUse(@TempDir Path dir) {
    h.server.down();
    h.make(b -> b.bootstrapFile(dir.resolve("missing.json")));
    assertEquals(ProviderState.ERROR, h.init());
    h.provider.shutdown();
    h.make(b -> b.bootstrap("{\"flags\": 3}"));
    assertEquals(ProviderState.ERROR, h.init());
  }

  @Test
  void stopsWaitingWhenShutDownDuringInitialize() throws Exception {
    h.server.answer = "hang";
    TogglerProvider p = h.make(b -> b.requestTimeout(Duration.ofSeconds(10)));
    Thread closer = new Thread(() -> {
      sleep(100);
      p.shutdown();
    });
    closer.start();
    long started = System.currentTimeMillis();
    Exception thrown = null;
    try {
      p.initialize(null);
    } catch (Exception e) {
      thrown = e;
    }
    assertTrue(thrown != null && thrown.getMessage().contains("shut down"), String.valueOf(thrown));
    assertTrue(System.currentTimeMillis() - started < 2_000);
    closer.join();
  }

  @Test
  void sendsIfNoneMatchAndDoesNothingOnNotModified() {
    h.server.setFlags(ON);
    h.make();
    h.init();
    eventually(() -> assertTrue(h.server.count("/sdk/v1/flags") >= 4));
    synchronized (h.server.requests) {
      assertNull(h.server.requests.get(0).ifNoneMatch);
      String etag = "\"" + h.server.version() + "\"";
      h.server.requests.stream().skip(1).forEach(r -> assertEquals(etag, r.ifNoneMatch));
    }
    assertEquals(List.of("PROVIDER_READY"), h.events());
  }

  @Test
  void namesTheFlagsANewSnapshotAddedChangedOrRemoved() {
    h.server.setFlags("{\"new-checkout\":{\"type\":\"boolean\",\"value\":true},\"banner\":{\"type\":\"string\",\"value\":\"Hi\"},"
        + "\"old\":{\"type\":\"number\",\"value\":1}}");
    h.make();
    h.init();
    h.server.setFlags("{\"new-checkout\":{\"type\":\"boolean\",\"value\":false},\"banner\":{\"type\":\"string\",\"value\":\"Hi\"},"
        + "\"added\":{\"type\":\"number\",\"value\":2}}");
    eventually(() -> assertEquals(List.of(List.of("added", "new-checkout", "old")), h.changed));
    assertEquals(false, h.value("new-checkout"));
    assertEquals(ErrorCode.FLAG_NOT_FOUND, h.client.getDoubleDetails("old", 0.0).getErrorCode());
  }

  @Test
  void keepsTheLastSnapshotWhileTheServerIsAwayGoesStaleAndRecovers() throws Exception {
    h.server.setFlags(ON);
    h.make(b -> b.staleAfter(Duration.ofMillis(200)));
    h.init();
    h.server.down();
    eventually(() -> assertEquals(List.of("PROVIDER_READY", "PROVIDER_STALE"), h.events()));
    assertEquals(ProviderState.STALE, h.client.getProviderState());
    assertTrue(h.value("new-checkout"));
    h.server.up();
    eventually(() -> assertEquals(List.of("PROVIDER_READY", "PROVIDER_STALE", "PROVIDER_READY"), h.events()));
  }

  @Test
  void reportsErrorOnA401KeepsTheLastSnapshotAndRetriesSlowly() {
    h.server.setFlags(ON);
    h.make();
    h.init();
    h.server.answer = "unauthorized";
    eventually(() -> assertEquals(List.of("PROVIDER_READY", "PROVIDER_ERROR"), h.events()));
    assertTrue(h.value("new-checkout"));
    long at = h.server.count("/sdk/v1/flags");
    sleep(80);
    assertEquals(at, h.server.count("/sdk/v1/flags")); // rejectedRetry (150ms), not pollInterval (20ms)
    h.server.answer = "ok";
    eventually(() -> assertEquals(List.of("PROVIDER_READY", "PROVIDER_ERROR", "PROVIDER_READY"), h.events()));
  }

  @Test
  void stopsPollingAtShutdown() {
    h.server.setFlags(OFF);
    h.make();
    h.init();
    h.provider.shutdown();
    long at = h.server.count("/sdk/v1/flags");
    sleep(100);
    assertEquals(at, h.server.count("/sdk/v1/flags"));
  }
}
