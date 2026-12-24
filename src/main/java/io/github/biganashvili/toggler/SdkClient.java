package io.github.biganashvili.toggler;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

/** Talks to the SDK endpoints (SPEC §4.1–4.3). */
final class SdkClient {
  private final HttpClient http;
  private final URI flagsUrl;
  private final URI streamUrl;
  private final URI usageUrl;
  private final String auth;
  private final Duration timeout;

  SdkClient(HttpClient http, URI base, String sdkKey, Duration timeout) {
    this.http = http;
    this.flagsUrl = URI.create(base + "/sdk/v1/flags");
    this.streamUrl = URI.create(base + "/sdk/v1/stream");
    this.usageUrl = URI.create(base + "/sdk/v1/usage");
    this.auth = "Bearer " + sdkKey;
    this.timeout = timeout;
  }

  /** The outcome of a fetch or a stream connection. */
  static final class Result {
    final Snapshot snap; // null when not modified, failed, or a stream
    final InputStream body; // an open stream's body, else null
    final boolean unauthorized;
    final Exception error;

    private Result(Snapshot snap, InputStream body, boolean unauthorized, Exception error) {
      this.snap = snap;
      this.body = body;
      this.unauthorized = unauthorized;
      this.error = error;
    }

    static Result ok(Snapshot snap) {
      return new Result(snap, null, false, null);
    }

    static Result failed(Exception error) {
      return new Result(null, null, false, error);
    }
  }

  static final class KeyRejectedException extends IOException {
    private static final long serialVersionUID = 1L;

    KeyRejectedException(String what) {
      super(what + ": the SDK key was rejected (401)");
    }
  }

  /** GET /sdk/v1/flags, sending etag as If-None-Match if there is one. */
  Result fetch(String etag) throws InterruptedException {
    String what = "fetching flags";
    HttpRequest.Builder req = get(flagsUrl, "application/json");
    if (!etag.isEmpty()) req.header("If-None-Match", etag);
    try {
      HttpResponse<InputStream> res = http.send(req.build(), HttpResponse.BodyHandlers.ofInputStream());
      try (InputStream body = res.body()) {
        Result failed = check(res.statusCode(), what);
        if (failed != null) return failed;
        if (res.statusCode() == 304) return Result.ok(null);
        String text = new String(readLimited(body), StandardCharsets.UTF_8);
        return Result.ok(Snapshot.parse(text, res.headers().firstValue("ETag").orElse("")));
      }
    } catch (IOException | IllegalArgumentException e) {
      return Result.failed(new IOException(what + ": " + reason(e), e));
    }
  }

  /**
   * Opens GET /sdk/v1/stream, resuming after lastId if there is one. The request timeout covers
   * only the wait for the response headers; the body stays open until it is closed.
   */
  Result openStream(String lastId) throws InterruptedException {
    String what = "opening the stream";
    HttpRequest.Builder req = get(streamUrl, "text/event-stream");
    if (!lastId.isEmpty()) req.header("Last-Event-ID", lastId);
    try {
      HttpResponse<InputStream> res = http.send(req.build(), HttpResponse.BodyHandlers.ofInputStream());
      Result failed = check(res.statusCode(), what);
      if (failed != null || res.statusCode() != 200) {
        res.body().close();
        return failed != null ? failed : Result.failed(new IOException(what + ": unexpected status " + res.statusCode()));
      }
      return new Result(null, res.body(), false, null);
    } catch (IOException e) {
      return Result.failed(new IOException(what + ": " + reason(e), e));
    }
  }

  /** POST /sdk/v1/usage. It throws if the report isn't accepted. */
  void report(String json) throws IOException, InterruptedException {
    String what = "reporting usage";
    HttpRequest req = HttpRequest.newBuilder(usageUrl)
        .timeout(timeout)
        .header("Authorization", auth)
        .header("Content-Type", "application/json")
        .POST(HttpRequest.BodyPublishers.ofString(json))
        .build();
    int status;
    try {
      status = http.send(req, HttpResponse.BodyHandlers.discarding()).statusCode();
    } catch (IOException e) {
      throw new IOException(what + ": " + reason(e), e);
    }
    if (status == 401) throw new KeyRejectedException(what);
    if (status < 200 || status > 299) throw new IOException(what + ": unexpected status " + status);
  }

  private HttpRequest.Builder get(URI url, String accept) {
    return HttpRequest.newBuilder(url).timeout(timeout).header("Authorization", auth).header("Accept", accept).GET();
  }

  /** The failure a status is, or null for 200 and 304. */
  private static Result check(int status, String what) {
    if (status == 200 || status == 304) return null;
    if (status == 401) return new Result(null, null, true, new KeyRejectedException(what));
    return Result.failed(new IOException(what + ": unexpected status " + status));
  }

  private static byte[] readLimited(InputStream in) throws IOException {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    byte[] buf = new byte[16 << 10];
    int n;
    while ((n = in.read(buf)) >= 0) {
      if (out.size() + n > Timings.MAX_SNAPSHOT_BYTES) throw new IOException("the snapshot is too large");
      out.write(buf, 0, n);
    }
    return out.toByteArray();
  }

  /**
   * A message for a failure and its causes. Java's HTTP client often gives none (a refused
   * connection is a bare ConnectException), so the type stands in; repeats are left out.
   */
  static String reason(Throwable e) {
    if (e instanceof HttpTimeoutException) return "timed out";
    StringBuilder b = new StringBuilder();
    String last = null;
    for (Throwable t = e; t != null; t = t.getCause() == t ? null : t.getCause()) {
      String msg = t.getMessage();
      String part = msg == null || msg.isEmpty() ? t.getClass().getSimpleName() : msg;
      if (last != null && (last.contains(part) || part.equals(last))) continue;
      b.append(b.length() == 0 ? part : " (" + part + ")");
      last = part;
    }
    return b.toString();
  }
}
