package io.github.biganashvili.toggler;

/** How a provider learns about changes. */
public enum Mode {
  /** Fetch the snapshot every poll interval. The default. */
  POLLING,
  /**
   * Keep a server-sent event stream open, so changes arrive within seconds,
   * and poll while the stream keeps failing.
   */
  STREAMING
}
