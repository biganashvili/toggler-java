package io.github.biganashvili.toggler;

import io.github.biganashvili.toggler.internal.Json;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** One version of an environment's flags. Never changed once built. */
final class Snapshot {
  final String etag;
  final long version; // the server's version, also the stream's event id
  final Map<String, Flag> flags;

  static final class Flag {
    final String type; // boolean, string, number or object
    final Object value; // as Json reads it

    Flag(String type, Object value) {
      this.type = type;
      this.value = value;
    }
  }

  private Snapshot(String etag, long version, Map<String, Flag> flags) {
    this.etag = etag;
    this.version = version;
    this.flags = Collections.unmodifiableMap(flags);
  }

  /** Reads a snapshot in the GET /sdk/v1/flags format. It throws IllegalArgumentException if it isn't one. */
  static Snapshot parse(String text, String etag) {
    Object doc;
    try {
      doc = Json.parse(text);
    } catch (IllegalArgumentException e) {
      throw new IllegalArgumentException("reading snapshot: " + e.getMessage(), e);
    }
    if (!(doc instanceof Map) || !(((Map<?, ?>) doc).get("flags") instanceof Map)) {
      throw new IllegalArgumentException("reading snapshot: no flags object");
    }
    Map<?, ?> m = (Map<?, ?>) doc;
    long version = 0;
    Object v = m.get("version");
    if (v != null) {
      if (!(v instanceof BigDecimal)) throw new IllegalArgumentException("reading snapshot: version is not a number");
      try {
        version = ((BigDecimal) v).longValueExact();
      } catch (ArithmeticException e) {
        throw new IllegalArgumentException("reading snapshot: version is not a whole number");
      }
    }
    Map<String, Flag> flags = new HashMap<>();
    for (Map.Entry<?, ?> e : ((Map<?, ?>) m.get("flags")).entrySet()) {
      Object f = e.getValue();
      if (!(f instanceof Map) || !(((Map<?, ?>) f).get("type") instanceof String) || !((Map<?, ?>) f).containsKey("value")) {
        throw new IllegalArgumentException("reading snapshot: flag \"" + e.getKey() + "\" needs a type and a value");
      }
      Map<?, ?> fm = (Map<?, ?>) f;
      flags.put((String) e.getKey(), new Flag((String) fm.get("type"), fm.get("value")));
    }
    return new Snapshot(etag == null ? "" : etag, version, flags);
  }

  /** The flags added, removed or changed (type or value) between two snapshots, sorted. */
  static List<String> changedKeys(Snapshot old, Snapshot next) {
    List<String> keys = new ArrayList<>();
    for (Map.Entry<String, Flag> e : next.flags.entrySet()) {
      Flag o = old.flags.get(e.getKey());
      if (o == null || !o.type.equals(e.getValue().type) || !jsonEquals(o.value, e.getValue().value)) keys.add(e.getKey());
    }
    for (String key : old.flags.keySet()) {
      if (!next.flags.containsKey(key)) keys.add(key);
    }
    Collections.sort(keys);
    return keys;
  }

  /** Compares two JSON values; numbers by value, so 1 equals 1.0. */
  static boolean jsonEquals(Object a, Object b) {
    if (a == null || b == null) return a == b;
    if (a instanceof BigDecimal && b instanceof BigDecimal) return ((BigDecimal) a).compareTo((BigDecimal) b) == 0;
    if (a instanceof List && b instanceof List) {
      List<?> la = (List<?>) a, lb = (List<?>) b;
      if (la.size() != lb.size()) return false;
      for (int k = 0; k < la.size(); k++) if (!jsonEquals(la.get(k), lb.get(k))) return false;
      return true;
    }
    if (a instanceof Map && b instanceof Map) {
      Map<?, ?> ma = (Map<?, ?>) a, mb = (Map<?, ?>) b;
      if (ma.size() != mb.size()) return false;
      for (Map.Entry<?, ?> e : ma.entrySet()) {
        if (!mb.containsKey(e.getKey()) || !jsonEquals(e.getValue(), mb.get(e.getKey()))) return false;
      }
      return true;
    }
    return a.equals(b);
  }
}
