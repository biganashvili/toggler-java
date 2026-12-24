import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.openfeature.sdk.Client;
import dev.openfeature.sdk.EventDetails;
import dev.openfeature.sdk.FlagEvaluationDetails;
import dev.openfeature.sdk.MutableStructure;
import dev.openfeature.sdk.OpenFeatureAPI;
import dev.openfeature.sdk.ProviderEvent;
import dev.openfeature.sdk.Value;
import io.github.biganashvili.toggler.Mode;
import io.github.biganashvili.toggler.TogglerOptions;
import io.github.biganashvili.toggler.TogglerProvider;
import io.github.biganashvili.toggler.internal.Json;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The conformance test adapter for this provider: a small HTTP server the Toggler conformance
 * runner drives (see the conformance suite's README in the main Toggler repository).
 *
 * <pre>
 * ./mvnw -q test-compile exec:java -Dexec.mainClass=Adapter -Dexec.args="--addr 127.0.0.1:7000"
 * </pre>
 */
public final class Adapter {
  /** One provider, registered with its own OpenFeature API. */
  private static final class Instance {
    OpenFeatureAPI api;
    Client client;
    TogglerProvider provider;
    Path tmpDir;
    final List<Map<String, Object>> events = Collections.synchronizedList(new ArrayList<>());
    final CountDownLatch inited = new CountDownLatch(1); // the init outcome's event has been handled
  }

  private static final Object lock = new Object(); // orders /init and /shutdown
  private static volatile Instance current;

  private static final class BadRequest extends Exception {
    private static final long serialVersionUID = 1L;
    final int status;

    BadRequest(String message, int status) {
      super(message);
      this.status = status;
    }
  }

  public static void main(String[] args) throws IOException {
    String addr = "127.0.0.1:7000";
    for (int i = 0; i < args.length - 1; i++) if (args[i].equals("--addr")) addr = args[i + 1];
    int colon = addr.lastIndexOf(':');
    HttpServer server = HttpServer.create(new InetSocketAddress(addr.substring(0, colon), Integer.parseInt(addr.substring(colon + 1))), 0);
    server.setExecutor(Executors.newCachedThreadPool());
    server.createContext("/", Adapter::handle);
    server.start();
    System.err.println("conformance adapter listening on " + addr);
  }

  private static void handle(HttpExchange ex) throws IOException {
    int status = 200;
    Object out;
    try (InputStream in = ex.getRequestBody()) {
      String text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
      Map<?, ?> body = text.isBlank() ? Map.of() : (Map<?, ?>) Json.parse(text);
      String route = ex.getRequestMethod() + " " + ex.getRequestURI().getPath();
      switch (route) {
        case "POST /init": out = init(body); break;
        case "POST /evaluate": out = evaluate(body); break;
        case "GET /status": out = Map.of("status", status()); break;
        case "GET /events": out = events(); break;
        case "POST /shutdown": shutdown(); out = Map.of(); break;
        default: throw new BadRequest("not found", 404);
      }
    } catch (BadRequest e) {
      status = e.status;
      out = Map.of("error", e.getMessage());
    } catch (Exception e) {
      status = 500;
      out = Map.of("error", String.valueOf(e));
    }
    byte[] bytes = Json.write(out).getBytes(StandardCharsets.UTF_8);
    ex.getResponseHeaders().set("Content-Type", "application/json");
    ex.sendResponseHeaders(status, bytes.length);
    try (OutputStream os = ex.getResponseBody()) {
      os.write(bytes);
    }
  }

  private static Object init(Map<?, ?> body) throws Exception {
    synchronized (lock) {
      shutdown();
      Instance inst = new Instance();
      TogglerOptions opts;
      try {
        opts = options(body, inst);
        inst.provider = new TogglerProvider(opts);
      } catch (IllegalArgumentException e) {
        cleanup(inst);
        throw new BadRequest(e.getMessage(), 400);
      }
      inst.api = OpenFeatureAPI.createIsolated();
      // Handlers for the provider's events only: the default provider's READY is no event of its.
      for (ProviderEvent type : new ProviderEvent[] {ProviderEvent.PROVIDER_READY, ProviderEvent.PROVIDER_ERROR,
          ProviderEvent.PROVIDER_STALE, ProviderEvent.PROVIDER_CONFIGURATION_CHANGED}) {
        inst.api.on(type, (EventDetails d) -> {
          if (!"toggler".equals(d.getProviderName())) return;
          Map<String, Object> e = new LinkedHashMap<>();
          e.put("type", type.name());
          e.put("flagsChanged", d.getFlagsChanged() == null ? List.of() : d.getFlagsChanged());
          inst.events.add(e);
          if (type == ProviderEvent.PROVIDER_READY || type == ProviderEvent.PROVIDER_ERROR) inst.inited.countDown();
        });
      }
      inst.client = inst.api.getClient();
      current = inst;
      try {
        inst.api.setProviderAndWait(inst.provider);
      } catch (RuntimeException e) {
        // A failed init is no adapter failure: the status says ERROR.
      }
      inst.inited.await(5, TimeUnit.SECONDS); // the status is set before the init event's handlers run
      return Map.of("status", inst.client.getProviderState().name());
    }
  }

  private static TogglerOptions options(Map<?, ?> body, Instance inst) throws IOException {
    TogglerOptions.Builder b = TogglerOptions.builder(String.valueOf(body.get("baseUrl")), String.valueOf(body.get("sdkKey")));
    Object o = body.get("options");
    if (o instanceof Map) {
      for (Map.Entry<?, ?> e : ((Map<?, ?>) o).entrySet()) {
        String name = String.valueOf(e.getKey());
        Object v = e.getValue();
        switch (name) {
          case "mode": b.mode(Mode.valueOf(String.valueOf(v).toUpperCase(Locale.ROOT))); break;
          case "pollInterval": b.pollInterval(duration(v)); break;
          case "requestTimeout": b.requestTimeout(duration(v)); break;
          case "staleAfter": b.staleAfter(duration(v)); break;
          case "usageReporting": b.usageReporting(Boolean.TRUE.equals(v)); break;
          case "bootstrap": b.bootstrap(Json.write(v)); break;
          case "bootstrapFile":
            inst.tmpDir = Files.createTempDirectory("toggler-bootstrap-");
            Path file = inst.tmpDir.resolve("flags.json");
            Files.writeString(file, Json.write(v));
            b.bootstrapFile(file);
            break;
          default:
            throw new IllegalArgumentException("option " + name + ": unknown option");
        }
      }
    }
    return b.build();
  }

  private static final Pattern PART = Pattern.compile("(\\d+(?:\\.\\d+)?)(ms|s|m|h)");

  /** A Go-style duration such as "5s" or "1m30s". */
  private static Duration duration(Object v) {
    String s = String.valueOf(v);
    if (!s.matches("(\\d+(\\.\\d+)?(ms|s|m|h))+")) throw new IllegalArgumentException("not a duration: " + s);
    Matcher m = PART.matcher(s);
    double ms = 0;
    while (m.find()) {
      double n = Double.parseDouble(m.group(1));
      switch (m.group(2)) {
        case "ms": ms += n; break;
        case "s": ms += n * 1_000; break;
        case "m": ms += n * 60_000; break;
        default: ms += n * 3_600_000;
      }
    }
    return Duration.ofMillis((long) ms);
  }

  private static Object evaluate(Map<?, ?> body) throws BadRequest {
    Instance inst = current;
    if (inst == null) throw new BadRequest("no provider; call /init first", 409);
    String flag = String.valueOf(body.get("flag"));
    Object def = body.get("default");
    FlagEvaluationDetails<?> d;
    Object value;
    switch (String.valueOf(body.get("type"))) {
      case "boolean":
        d = inst.client.getBooleanDetails(flag, (Boolean) def);
        value = d.getValue();
        break;
      case "string":
        d = inst.client.getStringDetails(flag, (String) def);
        value = d.getValue();
        break;
      case "number":
        d = inst.client.getDoubleDetails(flag, ((BigDecimal) def).doubleValue());
        value = d.getValue();
        break;
      case "object":
        FlagEvaluationDetails<Value> od = inst.client.getObjectDetails(flag, toValue(def));
        d = od;
        value = fromValue(od.getValue());
        break;
      default:
        throw new BadRequest("unknown type " + body.get("type"), 400);
    }
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("value", value);
    out.put("reason", d.getReason() == null ? "" : d.getReason());
    out.put("errorCode", d.getErrorCode() == null ? "" : d.getErrorCode().name());
    return out;
  }

  private static String status() {
    Instance inst = current;
    return inst == null ? "NOT_READY" : inst.client.getProviderState().name();
  }

  private static Object events() {
    Instance inst = current;
    List<Map<String, Object>> list = new ArrayList<>();
    if (inst != null) {
      synchronized (inst.events) {
        list.addAll(inst.events);
      }
    }
    return Map.of("events", list);
  }

  /** Shuts the current provider down. Its events and status stay readable. */
  private static void shutdown() {
    synchronized (lock) {
      Instance inst = current;
      if (inst == null) return;
      inst.provider.shutdown(); // at once, so its last usage report is sent before this returns
      inst.api.shutdown();
      cleanup(inst);
    }
  }

  private static void cleanup(Instance inst) {
    if (inst.tmpDir == null) return;
    try {
      Files.deleteIfExists(inst.tmpDir.resolve("flags.json"));
      Files.deleteIfExists(inst.tmpDir);
    } catch (IOException e) {
      System.err.println("removing " + inst.tmpDir + ": " + e);
    }
    inst.tmpDir = null;
  }

  private static Value toValue(Object v) {
    if (v == null) return new Value();
    if (v instanceof Boolean) return new Value((Boolean) v);
    if (v instanceof String) return new Value((String) v);
    if (v instanceof BigDecimal) return new Value(((BigDecimal) v).doubleValue());
    if (v instanceof List) {
      List<Value> l = new ArrayList<>();
      for (Object x : (List<?>) v) l.add(toValue(x));
      return new Value(l);
    }
    Map<String, Value> m = new LinkedHashMap<>();
    for (Map.Entry<?, ?> e : ((Map<?, ?>) v).entrySet()) m.put(String.valueOf(e.getKey()), toValue(e.getValue()));
    return new Value(new MutableStructure(m));
  }

  private static Object fromValue(Value v) {
    if (v == null || v.isNull()) return null;
    if (v.isList()) {
      List<Object> l = new ArrayList<>();
      for (Value x : v.asList()) l.add(fromValue(x));
      return l;
    }
    if (v.isStructure()) {
      Map<String, Object> m = new LinkedHashMap<>();
      for (Map.Entry<String, Value> e : v.asStructure().asMap().entrySet()) m.put(e.getKey(), fromValue(e.getValue()));
      return m;
    }
    return v.asObject();
  }
}
