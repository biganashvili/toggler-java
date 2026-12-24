package io.github.biganashvili.toggler;

import dev.openfeature.sdk.Client;
import dev.openfeature.sdk.EventDetails;
import dev.openfeature.sdk.OpenFeatureAPI;
import dev.openfeature.sdk.ProviderEvent;
import dev.openfeature.sdk.ProviderState;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.UnaryOperator;

/**
 * A fake server, and a provider for it registered with its own OpenFeature API, whose events are
 * recorded. Timings are short, so tests take milliseconds rather than minutes.
 */
final class Harness implements AutoCloseable {
  final FakeServer server;
  final List<String> events = Collections.synchronizedList(new ArrayList<>());
  final List<List<String>> changed = Collections.synchronizedList(new ArrayList<>());
  OpenFeatureAPI api;
  Client client;
  TogglerProvider provider;

  private static final long[] REAL = {Timings.minPollInterval, Timings.minBackoff, Timings.maxBackoff, Timings.rejectedRetry,
      Timings.streamIdle, Timings.streamRetry, Timings.usageInterval};

  Harness() throws IOException {
    Timings.minPollInterval = 20;
    Timings.minBackoff = 10;
    Timings.maxBackoff = 40;
    Timings.rejectedRetry = 150;
    Timings.streamIdle = 300;
    Timings.streamRetry = 400;
    Timings.usageInterval = 60_000;
    server = new FakeServer().start();
  }

  /** A provider for the server, polling every 20ms, with the options changed as given. */
  TogglerProvider make(UnaryOperator<TogglerOptions.Builder> opts) {
    provider = new TogglerProvider(opts.apply(TogglerOptions.builder(server.url(), "ffs_test").pollInterval(Duration.ofMillis(20))).build());
    api = OpenFeatureAPI.createIsolated();
    for (ProviderEvent type : ProviderEvent.values()) {
      api.on(type, (EventDetails d) -> {
        if (!"toggler".equals(d.getProviderName())) return; // the default provider's READY
        if (type == ProviderEvent.PROVIDER_CONFIGURATION_CHANGED) changed.add(d.getFlagsChanged());
        events.add(type.name());
      });
    }
    client = api.getClient();
    return provider;
  }

  TogglerProvider make() {
    return make(b -> b);
  }

  /** Registers the provider and waits for initialize(). It returns the resulting state. */
  ProviderState init() {
    try {
      api.setProviderAndWait(provider);
    } catch (RuntimeException e) {
      // ERROR: the state says so
    }
    return client.getProviderState();
  }

  boolean value(String key) {
    return client.getBooleanValue(key, false);
  }

  List<String> events() {
    synchronized (events) {
      return new ArrayList<>(events);
    }
  }

  @Override
  public void close() {
    if (provider != null) provider.shutdown();
    if (api != null) api.shutdown();
    server.close();
    Timings.minPollInterval = REAL[0];
    Timings.minBackoff = REAL[1];
    Timings.maxBackoff = REAL[2];
    Timings.rejectedRetry = REAL[3];
    Timings.streamIdle = REAL[4];
    Timings.streamRetry = REAL[5];
    Timings.usageInterval = REAL[6];
  }

  /** Retries check until it stops throwing, or rethrows after ms. */
  static void eventually(long ms, Runnable check) {
    long deadline = System.currentTimeMillis() + ms;
    for (;;) {
      try {
        check.run();
        return;
      } catch (AssertionError e) {
        if (System.currentTimeMillis() > deadline) throw e;
        sleep(10);
      }
    }
  }

  static void eventually(Runnable check) {
    eventually(3_000, check);
  }

  static void sleep(long ms) {
    try {
      Thread.sleep(ms);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  static final String ON = "{\"new-checkout\":{\"type\":\"boolean\",\"value\":true}}";
  static final String OFF = "{\"new-checkout\":{\"type\":\"boolean\",\"value\":false}}";
}
