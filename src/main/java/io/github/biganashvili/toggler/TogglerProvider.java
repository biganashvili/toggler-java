package io.github.biganashvili.toggler;

import dev.openfeature.sdk.ErrorCode;
import dev.openfeature.sdk.EvaluationContext;
import dev.openfeature.sdk.EventProvider;
import dev.openfeature.sdk.Metadata;
import dev.openfeature.sdk.MutableStructure;
import dev.openfeature.sdk.ProviderEvaluation;
import dev.openfeature.sdk.ProviderEventDetails;
import dev.openfeature.sdk.Reason;
import dev.openfeature.sdk.Value;
import io.github.biganashvili.toggler.internal.Json;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The Toggler OpenFeature provider. It evaluates flags in-process from a snapshot it keeps up to
 * date in the background, so evaluation never does I/O and never fails because the server is away
 * (SPEC §7).
 *
 * <pre>{@code
 * OpenFeatureAPI.getInstance().setProvider(new TogglerProvider(
 *     TogglerOptions.builder("https://flags.example.com", System.getenv("TOGGLER_SDK_KEY")).build()));
 * }</pre>
 *
 * <p>It logs through SLF4J, under this class's name, and never writes to stdout itself.
 */
public final class TogglerProvider extends EventProvider {
  private static final Logger log = LoggerFactory.getLogger(TogglerProvider.class);
  private static final String NAME = "toggler";

  private final TogglerOptions opts;
  private final Duration pollInterval;
  private final SdkClient client;
  private final Usage usage; // null when usage reporting is off
  private final AtomicReference<Snapshot> current = new AtomicReference<>(); // null until the first snapshot
  private final ScheduledThreadPoolExecutor timer;
  private final CountDownLatch stop = new CountDownLatch(1);

  private final Object lifecycle = new Object(); // orders starting against shutdown
  private boolean started; // guarded by lifecycle
  private boolean closed; // guarded by lifecycle
  private Loop loop; // guarded by lifecycle
  private Thread loopThread; // guarded by lifecycle

  /** Creates a provider; nothing happens until OpenFeature initializes it. */
  public TogglerProvider(TogglerOptions opts) {
    this.opts = opts;
    Duration min = Duration.ofMillis(Timings.minPollInterval);
    if (opts.pollInterval.compareTo(min) < 0) {
      log.warn("toggler: pollInterval {} is below the minimum; using {}", opts.pollInterval, min);
      this.pollInterval = min;
    } else {
      this.pollInterval = opts.pollInterval;
    }
    HttpClient http = opts.httpClient != null ? opts.httpClient : HttpClient.newBuilder().connectTimeout(opts.requestTimeout).build();
    this.client = new SdkClient(http, opts.baseUrl, opts.sdkKey, opts.requestTimeout);
    this.usage = opts.usageReporting ? new Usage() : null;
    this.timer = new ScheduledThreadPoolExecutor(1, r -> {
      Thread t = new Thread(r, "toggler-timer");
      t.setDaemon(true);
      return t;
    });
    timer.setRemoveOnCancelPolicy(true);
    timer.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
  }

  @Override
  public Metadata getMetadata() {
    return () -> NAME;
  }

  /**
   * Loads the bootstrap, if any, which makes the provider READY at once. Otherwise it waits for the
   * first snapshot, from a fetch or the stream, for at most requestTimeout. Without one it throws,
   * which OpenFeature reports as ERROR with a PROVIDER_ERROR event, and keeps trying in the
   * background: PROVIDER_READY follows the first snapshot (SPEC §7.2.1). Either way it then keeps
   * the snapshot up to date.
   */
  @Override
  public void initialize(EvaluationContext ctx) throws Exception {
    Snapshot bootstrap = loadBootstrap();
    CompletableFuture<Void> first = null;
    Loop l;
    synchronized (lifecycle) {
      if (started || closed) return;
      started = true;
      l = new Loop(client, current, new Emitter(), timer, stop, opts.mode, pollInterval, opts.staleAfter);
      if (bootstrap != null) {
        current.set(bootstrap);
        l.serving();
      } else {
        first = new CompletableFuture<>();
        l.awaitFirst(first);
      }
      loop = l;
      loopThread = new Thread(l, "toggler-updater");
      loopThread.setDaemon(true);
      loopThread.start();
      if (usage != null) {
        long every = Timings.usageInterval;
        timer.scheduleAtFixedRate(this::flushUsage, every, every, TimeUnit.MILLISECONDS);
      }
    }
    if (first == null) return;
    long ms = opts.requestTimeout.toMillis();
    ScheduledFuture<?> deadline = timer.schedule(() -> l.reportFirst(new TimeoutException(
        "toggler: no snapshot within the request timeout (" + ms + "ms); retrying in the background")), ms, TimeUnit.MILLISECONDS);
    try {
      first.get();
    } catch (ExecutionException e) {
      Throwable cause = e.getCause();
      throw cause instanceof Exception ? (Exception) cause : e;
    } finally {
      deadline.cancel(false);
    }
  }

  /** The bootstrap snapshot, or null if there is none or it can't be used, which is logged. */
  private Snapshot loadBootstrap() {
    String text = opts.bootstrap;
    String source = "";
    try {
      if (opts.bootstrapFile != null) {
        source = " " + opts.bootstrapFile;
        text = new String(Files.readAllBytes(opts.bootstrapFile), StandardCharsets.UTF_8);
      }
      return text == null ? null : Snapshot.parse(text, "");
    } catch (IOException | IllegalArgumentException e) {
      log.error("toggler: can't use the bootstrap{}; starting without it: {}", source, SdkClient.reason(e));
      return null;
    }
  }

  /**
   * Stops the background work and sends the usage counted since the last report, waiting at most
   * requestTimeout for it.
   */
  @Override
  public void shutdown() {
    Loop l;
    Thread t;
    synchronized (lifecycle) {
      if (closed) return;
      closed = true;
      stop.countDown();
      l = loop;
      t = loopThread;
    }
    if (l != null) {
      l.reportFirst(new IllegalStateException("toggler: the provider was shut down"));
      l.closeStream();
    }
    try {
      if (t != null) {
        t.interrupt();
        t.join(opts.requestTimeout.toMillis() + 1_000);
      }
      timer.shutdown(); // a usage report in flight finishes
      timer.awaitTermination(opts.requestTimeout.toMillis(), TimeUnit.MILLISECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
    flushUsage();
    super.shutdown();
  }

  /** Sends the window's counts, or drops them if that fails. */
  private void flushUsage() {
    if (usage == null) return;
    Map<String, Object> report = usage.take(Instant.now());
    if (report == null) return;
    try {
      client.report(Json.write(report));
    } catch (IOException e) {
      log.warn("toggler: can't report usage; dropping this window's counts for {} flags: {}",
          ((Map<?, ?>) report.get("flags")).size(), e.getMessage());
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    } catch (RuntimeException e) {
      log.warn("toggler: can't report usage; dropping this window's counts", e);
    }
  }

  // Evaluation is in-process, from the current snapshot, with no I/O, and never throws (SPEC §7.2.2).

  @Override
  public ProviderEvaluation<Boolean> getBooleanEvaluation(String key, Boolean def, EvaluationContext ctx) {
    return resolve(key, def, "boolean", v -> v instanceof Boolean ? (Boolean) v : null);
  }

  @Override
  public ProviderEvaluation<String> getStringEvaluation(String key, String def, EvaluationContext ctx) {
    return resolve(key, def, "string", v -> v instanceof String ? (String) v : null);
  }

  /** A number flag whose value is a whole number within int's range; otherwise TYPE_MISMATCH. */
  @Override
  public ProviderEvaluation<Integer> getIntegerEvaluation(String key, Integer def, EvaluationContext ctx) {
    return resolve(key, def, "number", v -> {
      try {
        return v instanceof BigDecimal ? ((BigDecimal) v).intValueExact() : null;
      } catch (ArithmeticException e) {
        return null;
      }
    });
  }

  /**
   * A number flag whose value is a whole number within long's range; otherwise TYPE_MISMATCH.
   * (No {@code @Override}: OpenFeature SDKs before 1.2x don't have this method.)
   */
  public ProviderEvaluation<Long> getLongEvaluation(String key, Long def, EvaluationContext ctx) {
    return resolve(key, def, "number", v -> {
      try {
        return v instanceof BigDecimal ? ((BigDecimal) v).longValueExact() : null;
      } catch (ArithmeticException e) {
        return null;
      }
    });
  }

  @Override
  public ProviderEvaluation<Double> getDoubleEvaluation(String key, Double def, EvaluationContext ctx) {
    return resolve(key, def, "number", v -> v instanceof BigDecimal ? ((BigDecimal) v).doubleValue() : null);
  }

  /** An object flag, as a fresh Value each time, so callers may change it. */
  @Override
  public ProviderEvaluation<Value> getObjectEvaluation(String key, Value def, EvaluationContext ctx) {
    return resolve(key, def, "object", TogglerProvider::toValue);
  }

  private <T> ProviderEvaluation<T> resolve(String key, T def, String type, Function<Object, T> pick) {
    try {
      Snapshot snap = current.get();
      if (snap == null) return failed(def, ErrorCode.PROVIDER_NOT_READY, "no snapshot yet");
      Snapshot.Flag f = key == null ? null : snap.flags.get(key);
      if (f == null) return failed(def, ErrorCode.FLAG_NOT_FOUND, "flag " + key + " is not in the snapshot");
      if (usage != null) usage.count(key); // only keys in the snapshot, which the server knows
      T value = f.type.equals(type) ? pick.apply(f.value) : null;
      if (value == null) return failed(def, ErrorCode.TYPE_MISMATCH, "flag " + key + " is a " + f.type);
      return ProviderEvaluation.<T>builder().value(value).reason(Reason.STATIC.toString()).build();
    } catch (RuntimeException e) {
      return failed(def, ErrorCode.GENERAL, String.valueOf(e));
    }
  }

  private static <T> ProviderEvaluation<T> failed(T def, ErrorCode code, String message) {
    return ProviderEvaluation.<T>builder().value(def).reason(Reason.ERROR.toString()).errorCode(code).errorMessage(message).build();
  }

  /** A JSON value as an OpenFeature Value. Whole numbers in int's range become Integers, others Doubles. */
  static Value toValue(Object v) {
    if (v == null) return new Value();
    if (v instanceof Boolean) return new Value((Boolean) v);
    if (v instanceof String) return new Value((String) v);
    if (v instanceof BigDecimal) {
      BigDecimal n = (BigDecimal) v;
      try {
        return new Value(n.intValueExact());
      } catch (ArithmeticException e) {
        return new Value(n.doubleValue());
      }
    }
    if (v instanceof List) {
      List<Value> list = new ArrayList<>();
      for (Object item : (List<?>) v) list.add(toValue(item));
      return new Value(list);
    }
    if (v instanceof Map) {
      Map<String, Value> m = new LinkedHashMap<>();
      for (Map.Entry<?, ?> e : ((Map<?, ?>) v).entrySet()) m.put(String.valueOf(e.getKey()), toValue(e.getValue()));
      return new Value(new MutableStructure(m));
    }
    throw new IllegalArgumentException("not a JSON value: " + v.getClass());
  }

  /** Sends the loop's events to OpenFeature. */
  private final class Emitter implements Loop.Events {
    @Override
    public void ready() {
      emitProviderReady(ProviderEventDetails.builder().build());
    }

    @Override
    public void stale() {
      emitProviderStale(ProviderEventDetails.builder().build());
    }

    @Override
    public void error(String message) {
      emitProviderError(ProviderEventDetails.builder().message(message).build());
    }

    @Override
    public void changed(List<String> flags) {
      emitProviderConfigurationChanged(ProviderEventDetails.builder().flagsChanged(flags).build());
    }
  }
}
