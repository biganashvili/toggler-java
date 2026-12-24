package io.github.biganashvili.toggler;

import java.net.URI;
import java.net.http.HttpClient;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Objects;

/**
 * Configures a {@link TogglerProvider} (SPEC §7.1). Build one with {@link #builder(String, String)}.
 *
 * <pre>{@code
 * TogglerOptions opts = TogglerOptions.builder("https://flags.example.com", System.getenv("TOGGLER_SDK_KEY"))
 *     .mode(Mode.STREAMING)
 *     .build();
 * }</pre>
 */
public final class TogglerOptions {
  final URI baseUrl;
  final String sdkKey;
  final Mode mode;
  final Duration pollInterval;
  final String bootstrap;
  final Path bootstrapFile;
  final boolean usageReporting;
  final Duration requestTimeout;
  final Duration staleAfter;
  final HttpClient httpClient;

  private TogglerOptions(Builder b) {
    this.baseUrl = b.baseUrl;
    this.sdkKey = b.sdkKey;
    this.mode = b.mode;
    this.pollInterval = b.pollInterval;
    this.bootstrap = b.bootstrap;
    this.bootstrapFile = b.bootstrapFile;
    this.usageReporting = b.usageReporting;
    this.requestTimeout = b.requestTimeout;
    this.staleAfter = b.staleAfter;
    this.httpClient = b.httpClient;
  }

  /**
   * Starts options for the server at baseUrl, such as {@code https://flags.example.com}, and an
   * environment's SDK key ({@code ffs_...}).
   */
  public static Builder builder(String baseUrl, String sdkKey) {
    return new Builder(baseUrl, sdkKey);
  }

  /** Builds {@link TogglerOptions}. */
  public static final class Builder {
    private final URI baseUrl;
    private final String sdkKey;
    private Mode mode = Mode.POLLING;
    private Duration pollInterval = Duration.ofSeconds(30);
    private String bootstrap;
    private Path bootstrapFile;
    private boolean usageReporting = true;
    private Duration requestTimeout = Duration.ofSeconds(10);
    private Duration staleAfter = Duration.ofMinutes(5);
    private HttpClient httpClient;

    private Builder(String baseUrl, String sdkKey) {
      if (baseUrl == null || baseUrl.isEmpty() || sdkKey == null || sdkKey.isEmpty()) {
        throw new IllegalArgumentException("toggler: baseUrl and sdkKey are required");
      }
      try {
        this.baseUrl = URI.create(baseUrl.replaceAll("/+$", ""));
      } catch (IllegalArgumentException e) {
        throw new IllegalArgumentException("toggler: baseUrl is not a URL: " + baseUrl, e);
      }
      this.sdkKey = sdkKey;
    }

    /** {@link Mode#POLLING} (the default) or {@link Mode#STREAMING}. */
    public Builder mode(Mode mode) {
      this.mode = Objects.requireNonNull(mode, "mode");
      return this;
    }

    /** How often to poll. Default 30s; anything below 5s is raised to 5s, with a warning. */
    public Builder pollInterval(Duration d) {
      this.pollInterval = positive(d, "pollInterval");
      return this;
    }

    /**
     * Flags to serve until the first fetch succeeds, so the provider is ready at once even with no
     * server: a snapshot in the GET /sdk/v1/flags format. A bootstrap that can't be read is logged
     * and ignored.
     */
    public Builder bootstrap(String snapshotJson) {
      this.bootstrap = Objects.requireNonNull(snapshotJson, "bootstrap");
      return this;
    }

    /** Like {@link #bootstrap(String)}, from a file. */
    public Builder bootstrapFile(Path file) {
      this.bootstrapFile = Objects.requireNonNull(file, "bootstrapFile");
      return this;
    }

    /** Whether to report how often each flag is evaluated. Default true. */
    public Builder usageReporting(boolean on) {
      this.usageReporting = on;
      return this;
    }

    /** How long one request may take. Default 10s. */
    public Builder requestTimeout(Duration d) {
      this.requestTimeout = positive(d, "requestTimeout");
      return this;
    }

    /** How long without a successful fetch before PROVIDER_STALE. Default 5m. */
    public Builder staleAfter(Duration d) {
      this.staleAfter = positive(d, "staleAfter");
      return this;
    }

    /** The HTTP client, for proxies and custom TLS. Default a new one. */
    public Builder httpClient(HttpClient client) {
      this.httpClient = Objects.requireNonNull(client, "httpClient");
      return this;
    }

    /** It throws IllegalArgumentException for contradictory options. */
    public TogglerOptions build() {
      if (bootstrap != null && bootstrapFile != null) {
        throw new IllegalArgumentException("toggler: give bootstrap or bootstrapFile, not both");
      }
      return new TogglerOptions(this);
    }

    private static Duration positive(Duration d, String name) {
      if (d == null || d.isNegative() || d.isZero()) {
        throw new IllegalArgumentException("toggler: " + name + " must be positive");
      }
      return d;
    }
  }
}
