package io.github.biganashvili.toggler;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;

/** Reads server-sent events, and heartbeat comments, from a stream's body (SPEC §4.2). */
final class SseReader implements Closeable {
  /** The type of the events that carry a snapshot. Their id is its version. */
  static final String SNAPSHOT_EVENT = "snapshot";

  /** One event, or a heartbeat. */
  static final class Event {
    static final Event PING = new Event(true, "", "");
    final boolean ping;
    final String type;
    final String data;

    Event(boolean ping, String type, String data) {
      this.ping = ping;
      this.type = type;
      this.data = data;
    }
  }

  private final InputStream in;
  private final Reader reader;
  private int pending = -1; // a character read ahead, after a \r

  SseReader(InputStream in) {
    this.in = in;
    this.reader = new InputStreamReader(in, StandardCharsets.UTF_8);
  }

  /** The next event, or null at the end of the body. An unfinished last event is dropped. */
  Event next() throws IOException {
    String type = "";
    StringBuilder data = null;
    String line;
    while ((line = readLine()) != null) {
      if (line.isEmpty()) { // the end of an event
        if (!type.isEmpty() || data != null) return new Event(false, type, data == null ? "" : data.toString());
        continue;
      }
      if (line.charAt(0) == ':') return Event.PING; // a comment: the server's heartbeat
      int colon = line.indexOf(':');
      String field = colon < 0 ? line : line.substring(0, colon);
      String value = colon < 0 ? "" : line.substring(colon + 1);
      if (value.startsWith(" ")) value = value.substring(1);
      if (field.equals("event")) {
        type = value;
      } else if (field.equals("data")) {
        if (data == null) {
          data = new StringBuilder();
        } else {
          data.append('\n');
        }
        data.append(value);
        if (data.length() > Timings.MAX_SNAPSHOT_BYTES) throw new IOException("a stream event is too large");
      }
    }
    return null;
  }

  /** A line ended by \n, \r or \r\n, or null at the end. */
  private String readLine() throws IOException {
    StringBuilder b = new StringBuilder();
    for (;;) {
      int c = pending >= 0 ? pending : reader.read();
      pending = -1;
      if (c < 0) return b.length() > 0 ? b.toString() : null;
      if (c == '\n') return b.toString();
      if (c == '\r') {
        int d = reader.read();
        if (d != '\n') pending = d;
        return b.toString();
      }
      b.append((char) c);
      if (b.length() > Timings.MAX_SNAPSHOT_BYTES) throw new IOException("a stream line is too large");
    }
  }

  @Override
  public void close() throws IOException {
    in.close();
  }
}
