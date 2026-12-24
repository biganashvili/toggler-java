package io.github.biganashvili.toggler;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.github.biganashvili.toggler.internal.Json;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** A Toggler SDK API for tests (SPEC §4): flags, stream and usage. */
final class FakeServer implements AutoCloseable {
  /** One request received. */
  static final class Recorded {
    final String path;
    final String ifNoneMatch;
    final String lastEventId;

    Recorded(String path, String ifNoneMatch, String lastEventId) {
      this.path = path;
      this.ifNoneMatch = ifNoneMatch;
      this.lastEventId = lastEventId;
    }
  }

  volatile String answer = "ok"; // ok, unauthorized or hang
  volatile boolean refuseStream;
  volatile int usageStatus = 202;
  final List<Recorded> requests = Collections.synchronizedList(new ArrayList<>());
  final List<Map<?, ?>> usage = Collections.synchronizedList(new ArrayList<>());

  private String flags = "{}"; // guarded by this
  private long version = 1; // guarded by this
  private final Set<HttpExchange> streams = ConcurrentHashMap.newKeySet();
  private final ExecutorService pool = Executors.newCachedThreadPool(r -> {
    Thread t = new Thread(r, "fake-server");
    t.setDaemon(true);
    return t;
  });
  private volatile CountDownLatch hang = new CountDownLatch(1);
  private HttpServer server;
  private int port;

  FakeServer start() throws IOException {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
    server.setExecutor(pool);
    server.createContext("/", this::handle);
    server.start();
    port = server.getAddress().getPort();
    return this;
  }

  String url() {
    return "http://127.0.0.1:" + port;
  }

  synchronized long version() {
    return version;
  }

  long count(String path) {
    synchronized (requests) {
      return requests.stream().filter(r -> r.path.equals(path)).count();
    }
  }

  /** Refuses connections until up(). */
  void down() {
    dropStreams();
    hang.countDown();
    server.stop(0);
  }

  void up() throws IOException {
    hang = new CountDownLatch(1);
    start();
  }

  @Override
  public void close() {
    down();
    pool.shutdownNow();
  }

  /** Serves these flags (a JSON object of flags) at the next version, and pushes them to open streams. */
  synchronized void setFlags(String flagsJson) {
    flags = flagsJson;
    version++;
    for (HttpExchange ex : streams) write(ex, snapshotEvent());
  }

  /** Sends raw text to open streams. */
  void send(String raw) {
    for (HttpExchange ex : streams) write(ex, raw);
  }

  void ping() {
    send(": ping\n\n");
  }

  void dropStreams() {
    for (HttpExchange ex : streams) ex.close();
    streams.clear();
  }

  private synchronized String body() {
    return "{\"version\":" + version + ",\"flags\":" + flags + "}";
  }

  private synchronized String snapshotEvent() {
    return "event: snapshot\nid: " + version + "\ndata: " + body() + "\n\n";
  }

  private void write(HttpExchange ex, String text) {
    try {
      OutputStream out = ex.getResponseBody();
      out.write(text.getBytes(StandardCharsets.UTF_8));
      out.flush();
    } catch (IOException e) {
      streams.remove(ex);
    }
  }

  private void handle(HttpExchange ex) throws IOException {
    String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
    String path = ex.getRequestURI().getPath();
    requests.add(new Recorded(path, ex.getRequestHeaders().getFirst("If-None-Match"), ex.getRequestHeaders().getFirst("Last-Event-ID")));
    if (answer.equals("hang")) {
      try {
        hang.await();
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
      ex.close();
      return;
    }
    if (answer.equals("unauthorized") || !"Bearer ffs_test".equals(ex.getRequestHeaders().getFirst("Authorization"))) {
      reply(ex, 401, "");
      return;
    }
    switch (path) {
      case "/sdk/v1/flags": {
        String etag = "\"" + version() + "\"";
        if (etag.equals(ex.getRequestHeaders().getFirst("If-None-Match"))) {
          ex.sendResponseHeaders(304, -1);
          ex.close();
        } else {
          ex.getResponseHeaders().set("ETag", etag);
          reply(ex, 200, body());
        }
        break;
      }
      case "/sdk/v1/stream":
        if (refuseStream) {
          reply(ex, 503, "");
          break;
        }
        ex.getResponseHeaders().set("Content-Type", "text/event-stream");
        ex.sendResponseHeaders(200, 0);
        synchronized (this) {
          streams.add(ex);
          write(ex, snapshotEvent());
        }
        break;
      case "/sdk/v1/usage":
        if (usageStatus < 300) usage.add((Map<?, ?>) Json.parse(body));
        reply(ex, usageStatus, "");
        break;
      default:
        reply(ex, 404, "");
    }
  }

  private static void reply(HttpExchange ex, int status, String text) throws IOException {
    byte[] b = text.getBytes(StandardCharsets.UTF_8);
    ex.sendResponseHeaders(status, b.length == 0 ? -1 : b.length);
    if (b.length > 0) {
      try (OutputStream out = ex.getResponseBody()) {
        out.write(b);
      }
    }
    ex.close();
  }
}
