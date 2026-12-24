package io.github.biganashvili.toggler;

/**
 * The provider's fixed timings (SPEC §7.2), in milliseconds. They are fields,
 * not constants, only so tests can shorten them.
 */
final class Timings {
  /** The shortest poll interval used (SPEC §7.1). */
  static volatile long minPollInterval = 5_000;
  /** Retry delays after a failed fetch or stream connection (SPEC §7.2.3). */
  static volatile long minBackoff = 1_000;
  static volatile long maxBackoff = 60_000;
  /** How often a rejected SDK key is tried again (SPEC §7.2.8). */
  static volatile long rejectedRetry = 5 * 60_000;
  /** Reconnect after this long without a stream event or heartbeat (SPEC §7.2.4). */
  static volatile long streamIdle = 60_000;
  /** After this many failed stream connections in a row, poll instead... */
  static volatile int maxStreamFailures = 3;
  /** ...and try the stream again this often. */
  static volatile long streamRetry = 5 * 60_000;
  /** How often usage is reported (SPEC §7.2.7). */
  static volatile long usageInterval = 60_000;

  /** The most flag keys one usage window counts (SPEC §7.2.7). */
  static final int MAX_USAGE_KEYS = 10_000;
  /** The most one fetch or stream event reads. */
  static final int MAX_SNAPSHOT_BYTES = 64 << 20;

  private Timings() {}
}
