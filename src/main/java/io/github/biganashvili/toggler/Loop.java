package io.github.biganashvili.toggler;

import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Keeps the snapshot up to date (SPEC §7.2.3–7.2.8). It runs on one thread; the timer thread
 * touches only what is synchronized: the status, the stale timer and initialize()'s outcome.
 */
final class Loop implements Runnable {
  private static final Logger log = LoggerFactory.getLogger(TogglerProvider.class);

  /** What the provider's events have reported so far. */
  enum Status {
    NO_SNAPSHOT,
    SERVING, // READY
    STALE, // no successful fetch for staleAfter
    KEY_REJECTED // the server answered 401
  }

  /** Where the loop's events go. */
  interface Events {
    void ready();

    void stale();

    void error(String message);

    void changed(List<String> flags);
  }

  private final SdkClient client;
  private final AtomicReference<Snapshot> current;
  private final Events events;
  private final ScheduledExecutorService timer;
  private final CountDownLatch stop; // counted down at shutdown
  private final boolean streaming;
  private final long pollInterval;
  private final long staleAfter;

  // Guarded by this.
  private Status status = Status.NO_SNAPSHOT;
  private CompletableFuture<Void> first; // initialize()'s outcome, until reported
  private ScheduledFuture<?> staleTask;

  // The loop thread's own.
  private int failures; // failed fetches in a row
  private boolean rejected; // the last fetch or connection got a 401
  private int streamFailures; // failed stream connections in a row
  private boolean streamed; // a stream has been open, so the next one resumes

  private volatile InputStream openStream; // closed at shutdown, to end a read

  Loop(SdkClient client, AtomicReference<Snapshot> current, Events events, ScheduledExecutorService timer,
      CountDownLatch stop, Mode mode, Duration pollInterval, Duration staleAfter) {
    this.client = client;
    this.current = current;
    this.events = events;
    this.timer = timer;
    this.stop = stop;
    this.streaming = mode == Mode.STREAMING;
    this.pollInterval = pollInterval.toMillis();
    this.staleAfter = staleAfter.toMillis();
  }

  /** The bootstrap is being served: the provider is READY already. */
  synchronized void serving() {
    status = Status.SERVING;
  }

  /**
   * Makes initialize() wait for the first attempt, whose outcome completes f. Until then
   * initialize()'s result reports READY or ERROR, so no event does.
   */
  synchronized void awaitFirst(CompletableFuture<Void> f) {
    first = f;
  }

  /** Completes initialize()'s wait, if it still waits, with err or success. */
  synchronized void reportFirst(Exception err) {
    CompletableFuture<Void> f = first;
    first = null;
    if (f == null) return;
    if (err == null) f.complete(null);
    else f.completeExceptionally(err);
  }

  private boolean stopped() {
    return stop.getCount() == 0;
  }

  @Override
  public void run() {
    resetStale();
    try {
      if (streaming) runStreaming();
      else runPolling();
    } catch (InterruptedException e) {
      // shut down
    } catch (RuntimeException e) {
      log.error("toggler: the update loop stopped", e);
    } finally {
      synchronized (this) {
        if (staleTask != null) staleTask.cancel(false);
      }
    }
  }

  private void runPolling() throws InterruptedException {
    while (!stopped()) {
      reportFirst(fetch());
      if (!sleep(delay(failures, pollInterval))) return;
    }
  }

  private void runStreaming() throws InterruptedException {
    while (!stopped()) {
      if (streamFailures >= Timings.maxStreamFailures) {
        log.warn("toggler: the stream failed {} times in a row; polling, and trying the stream again in {}ms",
            streamFailures, Timings.streamRetry);
        if (!pollFor(Timings.streamRetry)) return;
      }
      reportFirst(stream());
      if (!sleep(reconnectDelay())) return;
    }
  }

  /** Polls until ms have passed. It returns false if the provider stopped. */
  private boolean pollFor(long ms) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(ms);
    for (;;) {
      reportFirst(fetch());
      long rest = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
      if (rest <= 0) return !stopped();
      if (!sleep(Math.min(delay(failures, pollInterval), rest))) return false;
    }
  }

  /** Waits ms. It returns false if the provider stopped meanwhile. */
  private boolean sleep(long ms) throws InterruptedException {
    return ms <= 0 ? !stopped() : !stop.await(ms, TimeUnit.MILLISECONDS);
  }

  /** Fetches the snapshot once and acts on the outcome. */
  private Exception fetch() throws InterruptedException {
    Snapshot cur = current.get();
    SdkClient.Result res = client.fetch(cur == null ? "" : cur.etag);
    if (stopped()) throw new InterruptedException();
    if (res.unauthorized) reject(res.error);
    else if (res.error != null) failures = fail(failures, res.error);
    else succeed(res.snap);
    return res.error;
  }

  /**
   * Opens the stream once and serves its events until it ends, goes quiet for streamIdle, or the
   * provider stops. It returns why no snapshot arrived, if none did, for initialize().
   */
  private Exception stream() throws InterruptedException {
    SdkClient.Result conn = connect();
    if (conn.body == null) return conn.error;
    openStream = conn.body;
    AtomicBoolean quiet = new AtomicBoolean();
    ScheduledFuture<?> idle = null;
    try (SseReader reader = new SseReader(conn.body)) {
      idle = watchIdle(conn.body, quiet, null);
      if (stopped()) throw new InterruptedException();
      SseReader.Event ev;
      while ((ev = reader.next()) != null) {
        idle = watchIdle(conn.body, quiet, idle);
        if (ev.ping) {
          succeed(null);
        } else if (ev.type.equals(SseReader.SNAPSHOT_EVENT)) {
          Snapshot snap;
          try {
            snap = Snapshot.parse(ev.data, "");
          } catch (IllegalArgumentException e) {
            log.error("toggler: the stream sent a snapshot that can't be read; reconnecting: {}", e.getMessage());
            return e;
          }
          succeed(snap);
          reportFirst(null);
        }
      }
      if (stopped()) throw new InterruptedException();
      log.info("toggler: the stream ended; reconnecting");
      return new IOException("the stream ended");
    } catch (IOException e) {
      if (stopped()) throw new InterruptedException();
      if (quiet.get()) {
        log.warn("toggler: no event or heartbeat on the stream for {}ms; reconnecting", Timings.streamIdle);
        return new IOException("the stream went quiet");
      }
      log.info("toggler: the stream broke; reconnecting: {}", SdkClient.reason(e));
      return new IOException("the stream broke: " + SdkClient.reason(e), e);
    } finally {
      if (idle != null) idle.cancel(false);
      openStream = null;
    }
  }

  /** (Re)starts the idle watch: after streamIdle without an event, the stream is closed. */
  private ScheduledFuture<?> watchIdle(InputStream body, AtomicBoolean quiet, ScheduledFuture<?> previous) {
    if (previous != null) previous.cancel(false);
    try {
      return timer.schedule(() -> {
        quiet.set(true);
        closeQuietly(body);
      }, Timings.streamIdle, TimeUnit.MILLISECONDS);
    } catch (RejectedExecutionException e) {
      return null; // shutting down
    }
  }

  /** Ends a read of the open stream, for shutdown. */
  void closeStream() {
    InputStream s = openStream;
    if (s != null) closeQuietly(s);
  }

  private static void closeQuietly(InputStream s) {
    try {
      s.close();
    } catch (IOException | RuntimeException e) {
      // nothing to do
    }
  }

  /** Opens the stream, resuming after the current snapshot's version if a stream has been open before. */
  private SdkClient.Result connect() throws InterruptedException {
    Snapshot cur = current.get();
    String lastId = streamed && cur != null ? Long.toString(cur.version) : "";
    SdkClient.Result res = client.openStream(lastId);
    if (stopped()) {
      if (res.body != null) closeQuietly(res.body);
      throw new InterruptedException();
    }
    if (res.unauthorized) {
      reject(res.error);
    } else if (res.error != null) {
      streamFailures = fail(streamFailures, res.error);
    } else {
      streamed = true;
      streamFailures = 0;
      succeed(null); // the server is there and accepts the key
    }
    return res;
  }

  /**
   * Records a successful contact with the server: a fetch, a stream connection or a stream event.
   * It serves the new snapshot, if any, and reports READY if that is news.
   */
  private synchronized void succeed(Snapshot next) {
    failures = 0;
    rejected = false;
    resetStale();
    if (next != null) replace(next);
    if (status != Status.SERVING && current.get() != null) {
      status = Status.SERVING;
      if (first == null) emit(events::ready);
    }
  }

  /** Counts a failed fetch or connection, for backoff, and keeps the last snapshot. */
  private int fail(int failures, Exception err) {
    rejected = false;
    if (current.get() != null) {
      log.warn("toggler: contacting the server failed; keeping the last snapshot: {}", err.getMessage());
    } else {
      log.warn("toggler: no snapshot yet; retrying in the background: {}", err.getMessage());
    }
    return failures + 1;
  }

  /** Handles a 401: log it, report ERROR once, keep the last snapshot, and retry every rejectedRetry. */
  private synchronized void reject(Exception err) {
    rejected = true;
    log.error("toggler: {}; check the SDK key. Retrying in {}ms", err.getMessage(), Timings.rejectedRetry);
    if (status != Status.KEY_REJECTED) {
      status = Status.KEY_REJECTED;
      if (first == null) emit(() -> events.error(err.getMessage()));
    }
  }

  private synchronized void resetStale() {
    if (staleTask != null) staleTask.cancel(false);
    try {
      staleTask = timer.schedule(this::goStale, staleAfter, TimeUnit.MILLISECONDS);
    } catch (RejectedExecutionException e) {
      staleTask = null; // shutting down
    }
  }

  /** Reports STALE when nothing has come from the server for staleAfter while serving (SPEC §7.2.5). */
  private synchronized void goStale() {
    if (status != Status.SERVING || stopped()) return;
    status = Status.STALE;
    log.warn("toggler: nothing from the server for {}ms; serving the last snapshot", staleAfter);
    emit(events::stale);
  }

  /** How long to wait before the next attempt: rejectedRetry after a 401, healthy when all is well, else backoff. */
  private long delay(int failures, long healthy) {
    if (rejected) return Timings.rejectedRetry;
    if (failures == 0) return healthy;
    return backoff(failures);
  }

  /**
   * How long to wait before the next stream connection: none once falling back, as runStreaming
   * polls instead, and otherwise backoff even after a clean end, so a server that keeps dropping
   * streams isn't hammered.
   */
  private long reconnectDelay() {
    if (streamFailures >= Timings.maxStreamFailures) return 0;
    return delay(streamFailures + 1, 0);
  }

  /** Exponential backoff with jitter between minBackoff and maxBackoff: 1–2s after one failure, up to 30–60s. */
  static long backoff(int failures) {
    long ceiling = failures < 8 ? Math.min(Timings.maxBackoff, 2 * Timings.minBackoff << (failures - 1)) : Timings.maxBackoff;
    return ceiling / 2 + ThreadLocalRandom.current().nextLong(ceiling / 2 + 1);
  }

  /** Serves a new snapshot, and names the flags it changed, if any. */
  private void replace(Snapshot next) {
    Snapshot old = current.getAndSet(next);
    if (old == null) return; // the first snapshot makes the provider READY; it is no change
    List<String> keys = Snapshot.changedKeys(old, next);
    if (!keys.isEmpty()) emit(() -> events.changed(keys));
  }

  private void emit(Runnable event) {
    if (!stopped()) event.run();
  }
}
